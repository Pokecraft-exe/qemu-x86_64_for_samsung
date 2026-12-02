/*
 * USB HID pen tablet and touchscreen fed from a character device
 * (local Android port).
 *
 * usb-pen-tablet: generic USB HID digitizer (Usage Page 0x0D, Pen) with
 * absolute position, tip pressure (4096 levels), X/Y tilt, barrel (side)
 * button, eraser and in-range (hover).
 *
 * usb-touchscreen: generic USB HID multi-touch screen (Usage Page 0x0D,
 * Touch Screen), up to 5 contacts per report ("parallel mode"), with the
 * Contact Count Maximum and Device Mode feature reports Windows expects.
 *
 * Windows 7 and later and Linux (hid-generic / hid-multitouch) drive both
 * with in-box drivers. QEMU's input layer has no pressure, tilt or
 * multi-touch contacts, so samples come from a chardev, written by the
 * Android app as fixed-size little-endian packets:
 *
 * pen (10 bytes):
 *   0     'P' (0x50)
 *   1     flags: bit0 tip, bit1 barrel, bit2 invert (eraser end in range),
 *         bit3 eraser (eraser end touching), bit4 in range
 *   2-3   x, 0..32767 across the guest screen
 *   4-5   y, 0..32767
 *   6-7   pressure, 0..4095
 *   8     x tilt, signed degrees -90..90
 *   9     y tilt, signed degrees -90..90
 *
 * touch (32 bytes): one frame with all current contacts
 *   0     'T' (0x54)
 *   1     number of valid contacts (0..5)
 *   2..   5 x { contact id (0..127), flags (bit0 tip), x (u16), y (u16) }
 *         A lifted contact is sent once more with tip = 0.
 *
 * Usage: -chardev socket,id=pen,path=/path/pen.sock,server=on,wait=off
 *        -device usb-pen-tablet,chardev=pen
 *        -chardev socket,id=touch,path=/path/touch.sock,server=on,wait=off
 *        -device usb-touchscreen,chardev=touch
 *
 * Not intended for upstream submission (see docs/devel/code-provenance.rst).
 *
 * SPDX-License-Identifier: GPL-2.0-or-later
 */

#include "qemu/osdep.h"
#include "qapi/error.h"
#include "hw/usb/usb.h"
#include "hw/usb/hid.h"
#include "hw/core/qdev-properties.h"
#include "hw/core/qdev-properties-system.h"
#include "chardev/char-fe.h"
#include "migration/vmstate.h"
#include "desc.h"
#include "qom/object.h"

#define MAX_PACKET        32
#define MAX_REPORT        32
#define QUEUE_LEN         64

#define PEN_MAGIC         0x50
#define PEN_PACKET_SIZE   10
#define PEN_REPORT_SIZE   10

#define TOUCH_MAGIC       0x54
#define TOUCH_CONTACTS    5
#define TOUCH_PACKET_SIZE (2 + TOUCH_CONTACTS * 6)
#define TOUCH_REPORT_SIZE (1 + TOUCH_CONTACTS * 6 + 1)
#define TOUCH_REPORT_ID          1
#define TOUCH_FEATURE_MAX_ID     2
#define TOUCH_FEATURE_MODE_ID    3

typedef struct {
    uint8_t data[MAX_REPORT];
} HidReport;

struct USBPenState {
    USBDevice dev;
    USBEndpoint *intr;
    CharFrontend chr;
    bool touch;             /* touchscreen (true) or pen tablet (false) */

    uint8_t rx[MAX_PACKET];
    int rx_len;

    HidReport queue[QUEUE_LEN];
    int head, count;
    HidReport last;
    uint8_t idle;
    uint8_t protocol;
    uint8_t device_mode;
};

#define TYPE_USB_PEN "usb-pen-tablet"
#define TYPE_USB_TOUCHSCREEN "usb-touchscreen"
OBJECT_DECLARE_SIMPLE_TYPE(USBPenState, USB_PEN)

enum {
    STR_MANUFACTURER = 1,
    STR_PRODUCT,
    STR_SERIALNUMBER,
};

static const USBDescStrings pen_strings = {
    [STR_MANUFACTURER]     = "QEMU",
    [STR_PRODUCT]          = "QEMU USB Pen Tablet",
    [STR_SERIALNUMBER]     = "1",
};

static const USBDescStrings touch_strings = {
    [STR_MANUFACTURER]     = "QEMU",
    [STR_PRODUCT]          = "QEMU USB Touchscreen",
    [STR_SERIALNUMBER]     = "1",
};

/* ------------------------------------------------------------------ */
/* Report descriptors                                                 */
/* ------------------------------------------------------------------ */

static const uint8_t pen_report_descriptor[] = {
    0x05, 0x0d,         /* Usage Page (Digitizers) */
    0x09, 0x02,         /* Usage (Pen) */
    0xa1, 0x01,         /* Collection (Application) */
    0x85, 0x01,         /*   Report ID (1) */
    0x09, 0x20,         /*   Usage (Stylus) */
    0xa1, 0x00,         /*   Collection (Physical) */
    0x09, 0x42,         /*     Usage (Tip Switch) */
    0x09, 0x44,         /*     Usage (Barrel Switch) */
    0x09, 0x3c,         /*     Usage (Invert) */
    0x09, 0x45,         /*     Usage (Eraser) */
    0x09, 0x32,         /*     Usage (In Range) */
    0x15, 0x00,         /*     Logical Minimum (0) */
    0x25, 0x01,         /*     Logical Maximum (1) */
    0x75, 0x01,         /*     Report Size (1) */
    0x95, 0x05,         /*     Report Count (5) */
    0x81, 0x02,         /*     Input (Data, Variable, Absolute) */
    0x95, 0x03,         /*     Report Count (3) */
    0x81, 0x03,         /*     Input (Constant) padding */
    0x05, 0x01,         /*     Usage Page (Generic Desktop) */
    0x09, 0x30,         /*     Usage (X) */
    0x26, 0xff, 0x7f,   /*     Logical Maximum (32767) */
    0x35, 0x00,         /*     Physical Minimum (0) */
    0x46, 0xb8, 0x0b,   /*     Physical Maximum (3000) */
    0x55, 0x0e,         /*     Unit Exponent (-2) */
    0x65, 0x11,         /*     Unit (Centimeter) */
    0x75, 0x10,         /*     Report Size (16) */
    0x95, 0x01,         /*     Report Count (1) */
    0x81, 0x02,         /*     Input (Data, Variable, Absolute) */
    0x09, 0x31,         /*     Usage (Y) */
    0x46, 0xd0, 0x07,   /*     Physical Maximum (2000) */
    0x81, 0x02,         /*     Input (Data, Variable, Absolute) */
    0x45, 0x00,         /*     Physical Maximum (0) */
    0x55, 0x00,         /*     Unit Exponent (0) */
    0x65, 0x00,         /*     Unit (None) */
    0x05, 0x0d,         /*     Usage Page (Digitizers) */
    0x09, 0x30,         /*     Usage (Tip Pressure) */
    0x26, 0xff, 0x0f,   /*     Logical Maximum (4095) */
    0x81, 0x02,         /*     Input (Data, Variable, Absolute) */
    0x09, 0x3d,         /*     Usage (X Tilt) */
    0x09, 0x3e,         /*     Usage (Y Tilt) */
    0x15, 0xa6,         /*     Logical Minimum (-90) */
    0x25, 0x5a,         /*     Logical Maximum (90) */
    0x75, 0x08,         /*     Report Size (8) */
    0x95, 0x02,         /*     Report Count (2) */
    0x81, 0x02,         /*     Input (Data, Variable, Absolute) */
    0xc0,               /*   End Collection */
    0xc0,               /* End Collection */
};

/* One finger: tip switch + 7 bit padding, contact id, X, Y (6 bytes). */
#define TOUCH_FINGER                                                    \
    0x05, 0x0d,         /*   Usage Page (Digitizers) */                 \
    0x09, 0x22,         /*   Usage (Finger) */                          \
    0xa1, 0x02,         /*   Collection (Logical) */                    \
    0x09, 0x42,         /*     Usage (Tip Switch) */                    \
    0x15, 0x00,         /*     Logical Minimum (0) */                   \
    0x25, 0x01,         /*     Logical Maximum (1) */                   \
    0x75, 0x01,         /*     Report Size (1) */                       \
    0x95, 0x01,         /*     Report Count (1) */                      \
    0x81, 0x02,         /*     Input (Data, Variable, Absolute) */      \
    0x95, 0x07,         /*     Report Count (7) */                      \
    0x81, 0x03,         /*     Input (Constant) padding */              \
    0x09, 0x51,         /*     Usage (Contact Identifier) */            \
    0x25, 0x7f,         /*     Logical Maximum (127) */                 \
    0x75, 0x08,         /*     Report Size (8) */                       \
    0x95, 0x01,         /*     Report Count (1) */                      \
    0x81, 0x02,         /*     Input (Data, Variable, Absolute) */      \
    0x05, 0x01,         /*     Usage Page (Generic Desktop) */          \
    0x09, 0x30,         /*     Usage (X) */                             \
    0x26, 0xff, 0x7f,   /*     Logical Maximum (32767) */               \
    0x35, 0x00,         /*     Physical Minimum (0) */                  \
    0x46, 0xb8, 0x0b,   /*     Physical Maximum (3000) */               \
    0x55, 0x0e,         /*     Unit Exponent (-2) */                    \
    0x65, 0x11,         /*     Unit (Centimeter) */                     \
    0x75, 0x10,         /*     Report Size (16) */                      \
    0x81, 0x02,         /*     Input (Data, Variable, Absolute) */      \
    0x09, 0x31,         /*     Usage (Y) */                             \
    0x46, 0xd0, 0x07,   /*     Physical Maximum (2000) */               \
    0x81, 0x02,         /*     Input (Data, Variable, Absolute) */      \
    0x45, 0x00,         /*     Physical Maximum (0) */                  \
    0x55, 0x00,         /*     Unit Exponent (0) */                     \
    0x65, 0x00,         /*     Unit (None) */                           \
    0xc0                /*   End Collection */

static const uint8_t touch_report_descriptor[] = {
    0x05, 0x0d,         /* Usage Page (Digitizers) */
    0x09, 0x04,         /* Usage (Touch Screen) */
    0xa1, 0x01,         /* Collection (Application) */
    0x85, TOUCH_REPORT_ID, /* Report ID (1) */
    TOUCH_FINGER,
    TOUCH_FINGER,
    TOUCH_FINGER,
    TOUCH_FINGER,
    TOUCH_FINGER,
    0x05, 0x0d,         /*   Usage Page (Digitizers) */
    0x09, 0x54,         /*   Usage (Contact Count) */
    0x25, 0x7f,         /*   Logical Maximum (127) */
    0x75, 0x08,         /*   Report Size (8) */
    0x95, 0x01,         /*   Report Count (1) */
    0x81, 0x02,         /*   Input (Data, Variable, Absolute) */
    0x85, TOUCH_FEATURE_MAX_ID, /* Report ID (2) */
    0x09, 0x55,         /*   Usage (Contact Count Maximum) */
    0x25, TOUCH_CONTACTS, /* Logical Maximum (5) */
    0xb1, 0x02,         /*   Feature (Data, Variable, Absolute) */
    0xc0,               /* End Collection */

    0x09, 0x0e,         /* Usage (Device Configuration) */
    0xa1, 0x01,         /* Collection (Application) */
    0x85, TOUCH_FEATURE_MODE_ID, /* Report ID (3) */
    0x09, 0x23,         /*   Usage (Device Settings) */
    0xa1, 0x02,         /*   Collection (Logical) */
    0x09, 0x52,         /*     Usage (Device Mode) */
    0x09, 0x53,         /*     Usage (Device Identifier) */
    0x25, 0x0a,         /*     Logical Maximum (10) */
    0x95, 0x02,         /*     Report Count (2) */
    0xb1, 0x02,         /*     Feature (Data, Variable, Absolute) */
    0xc0,               /*   End Collection */
    0xc0,               /* End Collection */
};

/* ------------------------------------------------------------------ */
/* USB descriptors                                                    */
/* ------------------------------------------------------------------ */

#define HID_IFACE(report_desc, max_packet)                              \
    {                                                                   \
        .bInterfaceNumber              = 0,                             \
        .bNumEndpoints                 = 1,                             \
        .bInterfaceClass               = USB_CLASS_HID,                 \
        .bInterfaceSubClass            = 0x00,                          \
        .bInterfaceProtocol            = 0x00,                          \
        .ndesc                         = 1,                             \
        .descs = (USBDescOther[]) {                                     \
            {                                                           \
                .data = (uint8_t[]) {                                   \
                    0x09,          /*  u8  bLength */                   \
                    USB_DT_HID,    /*  u8  bDescriptorType */           \
                    0x11, 0x01,    /*  u16 HID_class (1.11) */          \
                    0x00,          /*  u8  country_code */              \
                    0x01,          /*  u8  num_descriptors */           \
                    USB_DT_REPORT, /*  u8  type: Report */              \
                    sizeof(report_desc) & 0xff,                         \
                    sizeof(report_desc) >> 8,                           \
                },                                                      \
            },                                                          \
        },                                                              \
        .eps = (USBDescEndpoint[]) {                                    \
            {                                                           \
                .bEndpointAddress      = USB_DIR_IN | 0x01,             \
                .bmAttributes          = USB_ENDPOINT_XFER_INT,         \
                .wMaxPacketSize        = max_packet,                    \
                .bInterval             = 0x02, /* 2 ms */               \
            },                                                          \
        },                                                              \
    }

static const USBDescIface desc_iface_pen =
    HID_IFACE(pen_report_descriptor, 16);
static const USBDescIface desc_iface_touch =
    HID_IFACE(touch_report_descriptor, 64);

#define HID_DEVICE(iface)                                               \
    {                                                                   \
        .bcdUSB                        = 0x0110,                        \
        .bMaxPacketSize0               = 8,                             \
        .bNumConfigurations            = 1,                             \
        .confs = (USBDescConfig[]) {                                    \
            {                                                           \
                .bNumInterfaces        = 1,                             \
                .bConfigurationValue   = 1,                             \
                .bmAttributes          = USB_CFG_ATT_ONE,               \
                .bMaxPower             = 50,                            \
                .nif = 1,                                               \
                .ifs = &iface,                                          \
            },                                                          \
        },                                                              \
    }

static const USBDescDevice desc_device_pen = HID_DEVICE(desc_iface_pen);
static const USBDescDevice desc_device_touch = HID_DEVICE(desc_iface_touch);

static const USBDesc desc_pen = {
    .id = {
        .idVendor          = 0x0627,
        .idProduct         = 0x0010,
        .bcdDevice         = 0x0001,
        .iManufacturer     = STR_MANUFACTURER,
        .iProduct          = STR_PRODUCT,
        .iSerialNumber     = STR_SERIALNUMBER,
    },
    .full = &desc_device_pen,
    .str  = pen_strings,
};

static const USBDesc desc_touch = {
    .id = {
        .idVendor          = 0x0627,
        .idProduct         = 0x0011,
        .bcdDevice         = 0x0001,
        .iManufacturer     = STR_MANUFACTURER,
        .iProduct          = STR_PRODUCT,
        .iSerialNumber     = STR_SERIALNUMBER,
    },
    .full = &desc_device_touch,
    .str  = touch_strings,
};

/* ------------------------------------------------------------------ */
/* Report queue and chardev input                                     */
/* ------------------------------------------------------------------ */

static int report_size(USBPenState *s)
{
    return s->touch ? TOUCH_REPORT_SIZE : PEN_REPORT_SIZE;
}

static void usb_pen_push(USBPenState *s, const HidReport *r)
{
    int tail;

    if (s->count == QUEUE_LEN) {
        /* Queue full: replace the newest sample. */
        tail = (s->head + s->count - 1) % QUEUE_LEN;
    } else {
        tail = (s->head + s->count) % QUEUE_LEN;
        s->count++;
    }
    s->queue[tail] = *r;
    s->last = *r;
    if (s->intr) {
        usb_wakeup(s->intr, 0);
    }
}

static void pen_packet(USBPenState *s, const uint8_t *p)
{
    HidReport r = { 0 };
    int x = lduw_le_p(p + 2), y = lduw_le_p(p + 4), z = lduw_le_p(p + 6);

    r.data[0] = 1;                      /* report ID */
    r.data[1] = p[1] & 0x1f;
    stw_le_p(&r.data[2], MIN(x, 0x7fff));
    stw_le_p(&r.data[4], MIN(y, 0x7fff));
    stw_le_p(&r.data[6], MIN(z, 0x0fff));
    r.data[8] = (uint8_t)MAX(MIN((int8_t)p[8], 90), -90);
    r.data[9] = (uint8_t)MAX(MIN((int8_t)p[9], 90), -90);
    usb_pen_push(s, &r);
}

static void touch_packet(USBPenState *s, const uint8_t *p)
{
    HidReport r = { 0 };
    int n = MIN(p[1], TOUCH_CONTACTS);

    r.data[0] = TOUCH_REPORT_ID;
    for (int i = 0; i < n; i++) {
        const uint8_t *in = p + 2 + i * 6;
        uint8_t *out = r.data + 1 + i * 6;
        out[0] = in[1] & 1;                         /* tip switch */
        out[1] = in[0] & 0x7f;                      /* contact id */
        stw_le_p(out + 2, MIN(lduw_le_p(in + 2), 0x7fff));
        stw_le_p(out + 4, MIN(lduw_le_p(in + 4), 0x7fff));
    }
    r.data[1 + TOUCH_CONTACTS * 6] = n;             /* contact count */
    usb_pen_push(s, &r);
}

static int usb_pen_can_read(void *opaque)
{
    return MAX_PACKET * 8;
}

static void usb_pen_read(void *opaque, const uint8_t *buf, int size)
{
    USBPenState *s = opaque;
    uint8_t magic = s->touch ? TOUCH_MAGIC : PEN_MAGIC;
    int packet = s->touch ? TOUCH_PACKET_SIZE : PEN_PACKET_SIZE;

    for (int i = 0; i < size; i++) {
        if (s->rx_len == 0 && buf[i] != magic) {
            continue;   /* resynchronise on the magic byte */
        }
        s->rx[s->rx_len++] = buf[i];
        if (s->rx_len == packet) {
            if (s->touch) {
                touch_packet(s, s->rx);
            } else {
                pen_packet(s, s->rx);
            }
            s->rx_len = 0;
        }
    }
}

static void usb_pen_event(void *opaque, QEMUChrEvent event)
{
    USBPenState *s = opaque;
    HidReport r;

    if (event != CHR_EVENT_CLOSED) {
        return;
    }
    /* The app went away: lift the pen / all fingers. */
    s->rx_len = 0;
    r = s->last;
    if (s->touch) {
        int n = r.data[1 + TOUCH_CONTACTS * 6];
        for (int i = 0; i < n && i < TOUCH_CONTACTS; i++) {
            r.data[1 + i * 6] = 0;
        }
    } else {
        r.data[0] = 1;
        r.data[1] = 0;
        stw_le_p(&r.data[6], 0);
    }
    usb_pen_push(s, &r);
}

/* ------------------------------------------------------------------ */
/* USB device                                                         */
/* ------------------------------------------------------------------ */

static void usb_pen_handle_reset(USBDevice *dev)
{
    USBPenState *s = USB_PEN(dev);

    s->head = s->count = 0;
    s->idle = 0;
    s->protocol = 1;
    s->device_mode = 0;
    memset(&s->last, 0, sizeof(s->last));
    s->last.data[0] = 1;
}

static void usb_pen_handle_control(USBDevice *dev, USBPacket *p,
               int request, int value, int index, int length, uint8_t *data)
{
    USBPenState *s = USB_PEN(dev);
    const uint8_t *rdesc = s->touch ? touch_report_descriptor
                                    : pen_report_descriptor;
    int rdesc_len = s->touch ? sizeof(touch_report_descriptor)
                             : sizeof(pen_report_descriptor);
    int ret, len;

    ret = usb_desc_handle_control(dev, p, request, value, index, length, data);
    if (ret >= 0) {
        return;
    }

    switch (request) {
    case InterfaceRequest | USB_REQ_GET_DESCRIPTOR:
        if ((value >> 8) == USB_DT_REPORT) {
            len = MIN(length, rdesc_len);
            memcpy(data, rdesc, len);
            p->actual_length = len;
        } else {
            p->status = USB_RET_STALL;
        }
        break;
    case HID_GET_REPORT:
        if (s->touch && (value >> 8) == 3) {            /* feature */
            if ((value & 0xff) == TOUCH_FEATURE_MAX_ID && length >= 2) {
                data[0] = TOUCH_FEATURE_MAX_ID;
                data[1] = TOUCH_CONTACTS;
                p->actual_length = 2;
            } else if ((value & 0xff) == TOUCH_FEATURE_MODE_ID && length >= 3) {
                data[0] = TOUCH_FEATURE_MODE_ID;
                data[1] = s->device_mode;
                data[2] = 0;
                p->actual_length = 3;
            } else {
                p->status = USB_RET_STALL;
            }
            break;
        }
        len = MIN(length, report_size(s));
        memcpy(data, s->last.data, len);
        p->actual_length = len;
        break;
    case HID_SET_REPORT:
        if (s->touch && (value >> 8) == 3 &&
            (value & 0xff) == TOUCH_FEATURE_MODE_ID && length >= 2) {
            s->device_mode = data[1];
        }
        break;
    case HID_GET_IDLE:
        data[0] = s->idle;
        p->actual_length = 1;
        break;
    case HID_SET_IDLE:
        s->idle = (uint8_t)(value >> 8);
        break;
    case HID_GET_PROTOCOL:
        data[0] = s->protocol;
        p->actual_length = 1;
        break;
    case HID_SET_PROTOCOL:
        s->protocol = value;
        break;
    default:
        p->status = USB_RET_STALL;
        break;
    }
}

static void usb_pen_handle_data(USBDevice *dev, USBPacket *p)
{
    USBPenState *s = USB_PEN(dev);

    if (p->pid == USB_TOKEN_IN && p->ep->nr == 1) {
        if (s->count == 0) {
            p->status = USB_RET_NAK;
            return;
        }
        usb_packet_copy(p, s->queue[s->head].data,
                        MIN(p->iov.size, report_size(s)));
        s->head = (s->head + 1) % QUEUE_LEN;
        s->count--;
        return;
    }
    p->status = USB_RET_STALL;
}

static void usb_pen_realize(USBDevice *dev, Error **errp)
{
    USBPenState *s = USB_PEN(dev);

    if (!qemu_chr_fe_backend_connected(&s->chr)) {
        error_setg(errp, "%s: property 'chardev' is required",
                   object_get_typename(OBJECT(dev)));
        return;
    }
    usb_desc_create_serial(dev);
    usb_desc_init(dev);
    s->intr = usb_ep_get(dev, USB_TOKEN_IN, 1);
    usb_pen_handle_reset(dev);
    qemu_chr_fe_set_handlers(&s->chr, usb_pen_can_read, usb_pen_read,
                             usb_pen_event, NULL, s, NULL, true);
}

static void usb_pen_unrealize(USBDevice *dev)
{
    USBPenState *s = USB_PEN(dev);

    qemu_chr_fe_deinit(&s->chr, false);
}

static const VMStateDescription vmstate_usb_pen = {
    .name = "usb-pen-tablet",
    .unmigratable = 1,
};

static const Property usb_pen_properties[] = {
    DEFINE_PROP_CHR("chardev", USBPenState, chr),
};

static void usb_pen_common_class_init(DeviceClass *dc, USBDeviceClass *uc)
{
    uc->realize        = usb_pen_realize;
    uc->unrealize      = usb_pen_unrealize;
    uc->handle_reset   = usb_pen_handle_reset;
    uc->handle_control = usb_pen_handle_control;
    uc->handle_data    = usb_pen_handle_data;
    set_bit(DEVICE_CATEGORY_INPUT, dc->categories);
    dc->vmsd = &vmstate_usb_pen;
    device_class_set_props(dc, usb_pen_properties);
}

static void usb_pen_class_init(ObjectClass *klass, const void *data)
{
    DeviceClass *dc = DEVICE_CLASS(klass);
    USBDeviceClass *uc = USB_DEVICE_CLASS(klass);

    usb_pen_common_class_init(dc, uc);
    uc->product_desc = "QEMU USB Pen Tablet";
    uc->usb_desc     = &desc_pen;
    dc->desc = "QEMU USB HID pen tablet (pressure, tilt) fed from a chardev";
}

static void usb_touch_class_init(ObjectClass *klass, const void *data)
{
    DeviceClass *dc = DEVICE_CLASS(klass);
    USBDeviceClass *uc = USB_DEVICE_CLASS(klass);

    /* Inherits handlers and properties from usb-pen-tablet. */
    uc->product_desc = "QEMU USB Touchscreen";
    uc->usb_desc     = &desc_touch;
    dc->desc = "QEMU USB HID multi-touch screen fed from a chardev";
}

static void usb_touch_instance_init(Object *obj)
{
    USB_PEN(obj)->touch = true;
}

static const TypeInfo usb_pen_types[] = {
    {
        .name          = TYPE_USB_PEN,
        .parent        = TYPE_USB_DEVICE,
        .instance_size = sizeof(USBPenState),
        .class_init    = usb_pen_class_init,
    },
    {
        .name          = TYPE_USB_TOUCHSCREEN,
        .parent        = TYPE_USB_PEN,   /* shares the implementation */
        .instance_init = usb_touch_instance_init,
        .class_init    = usb_touch_class_init,
    },
};

DEFINE_TYPES(usb_pen_types)
