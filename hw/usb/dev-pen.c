/*
 * USB HID pen tablet fed from a character device (local Android port).
 *
 * Presents a generic USB HID digitizer (Usage Page 0x0D, Pen): absolute
 * position, tip pressure (4096 levels), X/Y tilt, barrel (side) button,
 * eraser and in-range (hover). Windows 7 and later and Linux drive it with
 * their in-box HID digitizer support; no vendor driver is needed.
 *
 * Pen samples are not taken from QEMU's input layer (which has no pressure
 * or tilt axes) but from a chardev: the Android app writes fixed 10-byte
 * little-endian packets to it:
 *
 *   byte 0     'P' (0x50) magic
 *   byte 1     flags: bit0 tip, bit1 barrel, bit2 invert (eraser end in
 *              range), bit3 eraser (eraser end touching), bit4 in range
 *   byte 2-3   x, 0..32767 across the guest screen
 *   byte 4-5   y, 0..32767
 *   byte 6-7   pressure, 0..4095
 *   byte 8     x tilt, signed degrees -90..90
 *   byte 9     y tilt, signed degrees -90..90
 *
 * Usage: -chardev socket,id=pen,path=/path/pen.sock,server=on,wait=off
 *        -device usb-pen-tablet,chardev=pen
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

#define PEN_PACKET_SIZE   10
#define PEN_REPORT_SIZE   10
#define PEN_QUEUE_LEN     64
#define PEN_MAGIC         0x50

typedef struct {
    uint8_t data[PEN_REPORT_SIZE];
} PenReport;

struct USBPenState {
    USBDevice dev;
    USBEndpoint *intr;
    CharFrontend chr;

    uint8_t rx[PEN_PACKET_SIZE];
    int rx_len;

    PenReport queue[PEN_QUEUE_LEN];
    int head, count;
    PenReport last;
    uint8_t idle;
    uint8_t protocol;
};

#define TYPE_USB_PEN "usb-pen-tablet"
OBJECT_DECLARE_SIMPLE_TYPE(USBPenState, USB_PEN)

enum {
    STR_MANUFACTURER = 1,
    STR_PRODUCT,
    STR_SERIALNUMBER,
};

static const USBDescStrings desc_strings = {
    [STR_MANUFACTURER]     = "QEMU",
    [STR_PRODUCT]          = "QEMU USB Pen Tablet",
    [STR_SERIALNUMBER]     = "1",
};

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

static const USBDescIface desc_iface_pen = {
    .bInterfaceNumber              = 0,
    .bNumEndpoints                 = 1,
    .bInterfaceClass               = USB_CLASS_HID,
    .bInterfaceSubClass            = 0x00, /* no boot protocol */
    .bInterfaceProtocol            = 0x00,
    .ndesc                         = 1,
    .descs = (USBDescOther[]) {
        {
            /* HID descriptor */
            .data = (uint8_t[]) {
                0x09,          /*  u8  bLength */
                USB_DT_HID,    /*  u8  bDescriptorType */
                0x11, 0x01,    /*  u16 HID_class (1.11) */
                0x00,          /*  u8  country_code */
                0x01,          /*  u8  num_descriptors */
                USB_DT_REPORT, /*  u8  type: Report */
                sizeof(pen_report_descriptor), 0, /*  u16 len */
            },
        },
    },
    .eps = (USBDescEndpoint[]) {
        {
            .bEndpointAddress      = USB_DIR_IN | 0x01,
            .bmAttributes          = USB_ENDPOINT_XFER_INT,
            .wMaxPacketSize        = 16,
            .bInterval             = 0x02, /* 2 ms */
        },
    },
};

static const USBDescDevice desc_device_pen = {
    .bcdUSB                        = 0x0110,
    .bMaxPacketSize0               = 8,
    .bNumConfigurations            = 1,
    .confs = (USBDescConfig[]) {
        {
            .bNumInterfaces        = 1,
            .bConfigurationValue   = 1,
            .bmAttributes          = USB_CFG_ATT_ONE,
            .bMaxPower             = 50,
            .nif = 1,
            .ifs = &desc_iface_pen,
        },
    },
};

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
    .str  = desc_strings,
};

static void usb_pen_push(USBPenState *s, const PenReport *r)
{
    int tail;

    if (s->count == PEN_QUEUE_LEN) {
        /* Queue full: replace the newest sample, keep tip transitions. */
        tail = (s->head + s->count - 1) % PEN_QUEUE_LEN;
    } else {
        tail = (s->head + s->count) % PEN_QUEUE_LEN;
        s->count++;
    }
    s->queue[tail] = *r;
    s->last = *r;
    if (s->intr) {
        usb_wakeup(s->intr, 0);
    }
}

static void usb_pen_packet(USBPenState *s, const uint8_t *p)
{
    PenReport r;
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

static int usb_pen_can_read(void *opaque)
{
    return PEN_PACKET_SIZE * 16;
}

static void usb_pen_read(void *opaque, const uint8_t *buf, int size)
{
    USBPenState *s = opaque;

    for (int i = 0; i < size; i++) {
        if (s->rx_len == 0 && buf[i] != PEN_MAGIC) {
            continue;   /* resynchronise on the magic byte */
        }
        s->rx[s->rx_len++] = buf[i];
        if (s->rx_len == PEN_PACKET_SIZE) {
            usb_pen_packet(s, s->rx);
            s->rx_len = 0;
        }
    }
}

static void usb_pen_event(void *opaque, QEMUChrEvent event)
{
    USBPenState *s = opaque;

    if (event == CHR_EVENT_CLOSED) {
        /* The app went away: lift the pen out of range. */
        PenReport r = s->last;
        r.data[0] = 1;
        r.data[1] = 0;
        stw_le_p(&r.data[6], 0);
        s->rx_len = 0;
        usb_pen_push(s, &r);
    }
}

static void usb_pen_handle_reset(USBDevice *dev)
{
    USBPenState *s = USB_PEN(dev);

    s->head = s->count = 0;
    s->idle = 0;
    s->protocol = 1;
    memset(&s->last, 0, sizeof(s->last));
    s->last.data[0] = 1;
}

static void usb_pen_handle_control(USBDevice *dev, USBPacket *p,
               int request, int value, int index, int length, uint8_t *data)
{
    USBPenState *s = USB_PEN(dev);
    int ret;

    ret = usb_desc_handle_control(dev, p, request, value, index, length, data);
    if (ret >= 0) {
        return;
    }

    switch (request) {
    case InterfaceRequest | USB_REQ_GET_DESCRIPTOR:
        if ((value >> 8) == USB_DT_REPORT) {
            int len = MIN(length, (int)sizeof(pen_report_descriptor));
            memcpy(data, pen_report_descriptor, len);
            p->actual_length = len;
        } else {
            p->status = USB_RET_STALL;
        }
        break;
    case HID_GET_REPORT:
        memcpy(data, s->last.data, MIN(length, PEN_REPORT_SIZE));
        p->actual_length = MIN(length, PEN_REPORT_SIZE);
        break;
    case HID_SET_REPORT:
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
                        MIN(p->iov.size, PEN_REPORT_SIZE));
        s->head = (s->head + 1) % PEN_QUEUE_LEN;
        s->count--;
        return;
    }
    p->status = USB_RET_STALL;
}

static void usb_pen_realize(USBDevice *dev, Error **errp)
{
    USBPenState *s = USB_PEN(dev);

    if (!qemu_chr_fe_backend_connected(&s->chr)) {
        error_setg(errp, "usb-pen-tablet: property 'chardev' is required");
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

static void usb_pen_class_init(ObjectClass *klass, const void *data)
{
    DeviceClass *dc = DEVICE_CLASS(klass);
    USBDeviceClass *uc = USB_DEVICE_CLASS(klass);

    uc->product_desc   = "QEMU USB Pen Tablet";
    uc->usb_desc       = &desc_pen;
    uc->realize        = usb_pen_realize;
    uc->unrealize      = usb_pen_unrealize;
    uc->handle_reset   = usb_pen_handle_reset;
    uc->handle_control = usb_pen_handle_control;
    uc->handle_data    = usb_pen_handle_data;
    set_bit(DEVICE_CATEGORY_INPUT, dc->categories);
    dc->desc = "QEMU USB HID pen tablet (pressure, tilt) fed from a chardev";
    dc->vmsd = &vmstate_usb_pen;
    device_class_set_props(dc, usb_pen_properties);
}

static const TypeInfo usb_pen_info = {
    .name          = TYPE_USB_PEN,
    .parent        = TYPE_USB_DEVICE,
    .instance_size = sizeof(USBPenState),
    .class_init    = usb_pen_class_init,
};

static void usb_pen_register_types(void)
{
    type_register_static(&usb_pen_info);
}

type_init(usb_pen_register_types)
