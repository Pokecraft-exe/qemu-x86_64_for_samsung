/*
 * Coroutine backend for Android on AArch64 (local Android port).
 *
 * QEMU's ucontext and sigaltstack backends switch coroutines with
 * sigsetjmp()/siglongjmp(). Android's libc signs the return address stored
 * by sigsetjmp() with pointer authentication (PAC). A QEMU coroutine can
 * yield in one thread and be resumed in another, and there the
 * authentication in siglongjmp() fails: the process dies with SIGILL
 * (autiasp in _longjmp).
 *
 * This backend switches with a few lines of assembly instead. It saves
 * only the callee-saved registers of the AAPCS64 ABI (x19-x30, sp,
 * d8-d15). It signs nothing and never touches x18, which bionic uses as
 * the per-thread shadow call stack pointer, so coroutines can move freely
 * between threads.
 *
 * Not intended for upstream submission (see docs/devel/code-provenance.rst).
 *
 * SPDX-License-Identifier: GPL-2.0-or-later
 */

#include "qemu/osdep.h"
#include "qemu/coroutine_int.h"
#include "qemu/coroutine-tls.h"

#if !defined(__aarch64__)
#error "coroutine-android.c only supports AArch64"
#endif

/* Saved callee-saved state of a suspended coroutine (or thread). */
typedef struct {
    uint64_t gpr[12];   /* x19 .. x30 (x30 = resume address) */
    uint64_t sp;
    uint64_t fpr[8];    /* d8 .. d15 */
} AndroidCoContext;

QEMU_BUILD_BUG_ON(offsetof(AndroidCoContext, sp) != 96);
QEMU_BUILD_BUG_ON(offsetof(AndroidCoContext, fpr) != 104);

typedef struct {
    Coroutine base;
    void *stack;
    size_t stack_size;
    AndroidCoContext ctx;
} CoroutineAndroid;

/* Saves the current context into *from, resumes *to; returns the action
 * passed by whoever switches back to us. */
int android_co_switch(AndroidCoContext *from, AndroidCoContext *to,
                      int action);
/* First instruction run by a new coroutine (x19 = CoroutineAndroid *). */
void android_co_entry(void);
G_NORETURN void android_co_main(CoroutineAndroid *self);

asm(
    ".text\n"
    ".p2align 2\n"
    ".global android_co_switch\n"
    ".hidden android_co_switch\n"
    ".type android_co_switch, %function\n"
    "android_co_switch:\n"
    "    stp x19, x20, [x0, #0]\n"
    "    stp x21, x22, [x0, #16]\n"
    "    stp x23, x24, [x0, #32]\n"
    "    stp x25, x26, [x0, #48]\n"
    "    stp x27, x28, [x0, #64]\n"
    "    stp x29, x30, [x0, #80]\n"
    "    mov x9, sp\n"
    "    str x9, [x0, #96]\n"
    "    stp d8, d9, [x0, #104]\n"
    "    stp d10, d11, [x0, #120]\n"
    "    stp d12, d13, [x0, #136]\n"
    "    stp d14, d15, [x0, #152]\n"
    "    ldp x19, x20, [x1, #0]\n"
    "    ldp x21, x22, [x1, #16]\n"
    "    ldp x23, x24, [x1, #32]\n"
    "    ldp x25, x26, [x1, #48]\n"
    "    ldp x27, x28, [x1, #64]\n"
    "    ldp x29, x30, [x1, #80]\n"
    "    ldr x9, [x1, #96]\n"
    "    mov sp, x9\n"
    "    ldp d8, d9, [x1, #104]\n"
    "    ldp d10, d11, [x1, #120]\n"
    "    ldp d12, d13, [x1, #136]\n"
    "    ldp d14, d15, [x1, #152]\n"
    "    mov w0, w2\n"
    "    ret\n"
    ".size android_co_switch, .-android_co_switch\n"
    "\n"
    ".p2align 2\n"
    ".global android_co_entry\n"
    ".hidden android_co_entry\n"
    ".type android_co_entry, %function\n"
    "android_co_entry:\n"
    "    mov x0, x19\n"
    "    mov x29, xzr\n"       /* terminate frame chain for unwinders */
    "    mov x30, xzr\n"
    "    bl android_co_main\n"
    "    brk #0x1\n"
    ".size android_co_entry, .-android_co_entry\n"
);

/*
 * Per-thread coroutine bookkeeping
 */
QEMU_DEFINE_STATIC_CO_TLS(Coroutine *, current);
QEMU_DEFINE_STATIC_CO_TLS(CoroutineAndroid, leader);

G_NORETURN void __attribute__((used, visibility("hidden")))
android_co_main(CoroutineAndroid *self)
{
    Coroutine *co = &self->base;

    while (true) {
        co->entry(co->entry_arg);
        qemu_coroutine_switch(co, co->caller, COROUTINE_TERMINATE);
    }
}

Coroutine *qemu_coroutine_new(void)
{
    CoroutineAndroid *co = g_malloc0(sizeof(*co));

    co->stack_size = COROUTINE_STACK_SIZE;
    co->stack = qemu_alloc_stack(&co->stack_size);

    /* First switch to this coroutine "returns" into android_co_entry. */
    co->ctx.sp = ((uintptr_t)co->stack + co->stack_size) & ~(uintptr_t)15;
    co->ctx.gpr[0] = (uintptr_t)co;                       /* x19 */
    co->ctx.gpr[11] = (uintptr_t)android_co_entry;        /* x30 */

    return &co->base;
}

void qemu_coroutine_delete(Coroutine *co_)
{
    CoroutineAndroid *co = DO_UPCAST(CoroutineAndroid, base, co_);

    qemu_free_stack(co->stack, co->stack_size);
    g_free(co);
}

/*
 * noinline: the switch may return in a different thread, so nothing that
 * depends on the current thread (TLS addresses) may be cached across it.
 */
CoroutineAction __attribute__((noinline))
qemu_coroutine_switch(Coroutine *from_, Coroutine *to_,
                      CoroutineAction action)
{
    CoroutineAndroid *from = DO_UPCAST(CoroutineAndroid, base, from_);
    CoroutineAndroid *to = DO_UPCAST(CoroutineAndroid, base, to_);

    set_current(to_);
    return android_co_switch(&from->ctx, &to->ctx, action);
}

Coroutine *qemu_coroutine_self(void)
{
    Coroutine *self = get_current();
    CoroutineAndroid *leaderp = get_ptr_leader();

    if (!self) {
        self = &leaderp->base;
        set_current(self);
    }
    return self;
}

bool qemu_in_coroutine(void)
{
    Coroutine *self = get_current();

    return self && self->caller;
}
