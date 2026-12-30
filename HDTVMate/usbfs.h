// SPDX-License-Identifier: GPL-2.0-only
// The small libusb subset used by Native/HDTVMate, implemented directly on
// Linux usbfs. The caller supplies an already-open /dev/bus/usb file
// descriptor: from UsbDeviceConnection.getFileDescriptor() in an app, or from
// open() in a root development shell. Nothing here enumerates or resets USB.
#ifndef BDC_X1_USBFS_H
#define BDC_X1_USBFS_H
#include <errno.h>
#include <stdint.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>

enum {
    LIBUSB_SUCCESS = 0, LIBUSB_ERROR_IO = -1, LIBUSB_ERROR_INVALID_PARAM = -2,
    LIBUSB_ERROR_ACCESS = -3, LIBUSB_ERROR_NO_DEVICE = -4, LIBUSB_ERROR_BUSY = -6,
    LIBUSB_ERROR_TIMEOUT = -7, LIBUSB_ERROR_OVERFLOW = -8, LIBUSB_ERROR_PIPE = -9,
    LIBUSB_ERROR_INTERRUPTED = -10, LIBUSB_ERROR_NO_MEM = -11, LIBUSB_ERROR_OTHER = -99
};
typedef struct libusb_device_handle { int fd; } libusb_device_handle;

static inline int bdc_usbfs_error(int e) {
    switch (e) {
    case ETIMEDOUT: return LIBUSB_ERROR_TIMEOUT;
    case ENODEV: case ESHUTDOWN: return LIBUSB_ERROR_NO_DEVICE;
    case EBUSY: return LIBUSB_ERROR_BUSY;
    case EACCES: case EPERM: return LIBUSB_ERROR_ACCESS;
    case EPIPE: return LIBUSB_ERROR_PIPE;
    case EOVERFLOW: return LIBUSB_ERROR_OVERFLOW;
    case EINTR: return LIBUSB_ERROR_INTERRUPTED;
    case ENOMEM: return LIBUSB_ERROR_NO_MEM;
    case EINVAL: return LIBUSB_ERROR_INVALID_PARAM;
    default: return LIBUSB_ERROR_IO;
    }
}

// Synchronous bulk transfer. Used for the short command endpoints only; the
// TS endpoint is drained with queued URBs (see x1tuner.c) so that a timeout
// never discards bytes that were already received.
static inline int libusb_bulk_transfer(libusb_device_handle *h, unsigned char ep,
                                       unsigned char *data, int length, int *actual,
                                       unsigned int timeout) {
    struct usbdevfs_bulktransfer t = { ep, (unsigned)length, timeout, data };
    int n;
    do { n = ioctl(h->fd, USBDEVFS_BULK, &t); } while (n < 0 && errno == EINTR);
    if (actual) *actual = n < 0 ? 0 : n;
    return n < 0 ? bdc_usbfs_error(errno) : 0;
}

static inline int libusb_claim_interface(libusb_device_handle *h, int iface) {
    unsigned int i = (unsigned)iface;
    return ioctl(h->fd, USBDEVFS_CLAIMINTERFACE, &i) < 0 ? bdc_usbfs_error(errno) : 0;
}

static inline int libusb_release_interface(libusb_device_handle *h, int iface) {
    unsigned int i = (unsigned)iface;
    return ioctl(h->fd, USBDEVFS_RELEASEINTERFACE, &i) < 0 ? bdc_usbfs_error(errno) : 0;
}
#endif
