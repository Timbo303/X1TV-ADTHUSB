package net.djrtechnologies.x1tv;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;

import com.adth.driver.endeavoursl3000.Endeavour;

import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public class AdthUsbTuner {
    private static final String TAG = "AdthUsbTuner";
    private static final String ACTION_USB_PERMISSION = "net.djrtechnologies.x1tv.USB_PERMISSION";

    private static final int VID_ITE_1 = 0x048d;
    private static final int VID_ITE_2 = 0xa40a;

    public static final int STD_ATSC1 = 0;
    public static final int STD_ATSC3 = 1;

    public interface StreamCallback {
        void onStreamData(byte[] buffer, int length);
        void onTunerReady();
        void onTunerError(String message);
    }

    private final Context context;
    private final UsbManager usbManager;
    private final Endeavour endeavour;
    private final StreamCallback callback;

    private UsbDevice currentDevice;
    private UsbInterface usbInterface;
    private UsbDeviceConnection usbConnection;
    private UsbEndpoint epCmdOut;
    private UsbEndpoint epCmdIn;
    private UsbEndpoint epStreamIn;

    private final AtomicBoolean streaming = new AtomicBoolean(false);
    private Thread streamThread;
    private int currentStandard = -1;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (ACTION_USB_PERMISSION.equals(intent.getAction())) {
                synchronized (this) {
                    UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                        openDevice(device);
                    } else if (callback != null) {
                        callback.onTunerError("USB permission denied by user");
                    }
                }
            }
        }
    };

    public AdthUsbTuner(Context context, StreamCallback callback) {
        this.context = context.getApplicationContext();
        this.usbManager = (UsbManager) this.context.getSystemService(Context.USB_SERVICE);
        this.endeavour = new Endeavour();
        this.callback = callback;

        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            this.context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            this.context.registerReceiver(usbReceiver, filter);
        }
    }

    public boolean findAndOpenTuner() {
        if (usbManager == null) return false;

        HashMap<String, UsbDevice> deviceList = usbManager.getDeviceList();
        for (UsbDevice device : deviceList.values()) {
            if (isAdthTuner(device)) {
                Log.i(TAG, String.format("Found ADTH tuner: VID=0x%04x PID=0x%04x",
                        device.getVendorId(), device.getProductId()));
                if (usbManager.hasPermission(device)) {
                    return openDevice(device);
                } else {
                    int flags = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                            ? PendingIntent.FLAG_MUTABLE : 0;
                    PendingIntent pi = PendingIntent.getBroadcast(
                            context, 0, new Intent(ACTION_USB_PERMISSION), flags);
                    usbManager.requestPermission(device, pi);
                    return true;
                }
            }
        }

        Log.w(TAG, "No ADTH USB tuner found in UsbManager device list");
        return false;
    }

    private boolean isAdthTuner(UsbDevice device) {
        int vid = device.getVendorId();
        return vid == VID_ITE_1 || vid == VID_ITE_2;
    }

    private boolean openDevice(UsbDevice device) {
        close();

        if (device.getInterfaceCount() == 0) {
            if (callback != null) callback.onTunerError("USB device has no interfaces");
            return false;
        }

        UsbInterface intf = device.getInterface(0);
        UsbEndpoint foundCmdOut = null;
        UsbEndpoint foundCmdIn = null;
        UsbEndpoint foundStreamIn = null;

        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;

            if (ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                foundCmdOut = ep;
            } else if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                if (ep.getEndpointNumber() == 1) {
                    foundCmdIn = ep;
                } else {
                    foundStreamIn = ep;
                }
            }
        }

        if (foundStreamIn == null) {
            foundStreamIn = foundCmdIn;
        }

        if (foundCmdOut == null || foundCmdIn == null) {
            if (callback != null) callback.onTunerError("Missing required USB bulk endpoints");
            return false;
        }

        UsbDeviceConnection conn = usbManager.openDevice(device);
        if (conn == null || !conn.claimInterface(intf, true)) {
            if (conn != null) conn.close();
            if (callback != null) callback.onTunerError("Failed to open/claim USB interface");
            return false;
        }

        this.currentDevice = device;
        this.usbInterface = intf;
        this.usbConnection = conn;
        this.epCmdOut = foundCmdOut;
        this.epCmdIn = foundCmdIn;
        this.epStreamIn = foundStreamIn;

        endeavour.setUsbConnection(conn, epCmdOut, epCmdIn);
        Log.i(TAG, String.format("USB opened: cmdOut=0x%02x cmdIn=0x%02x streamIn=0x%02x",
                epCmdOut.getAddress(), epCmdIn.getAddress(), epStreamIn.getAddress()));

        if (callback != null) callback.onTunerReady();
        return true;
    }

    public boolean tuneAtsc3(int frequencyKHz, int plpIndex) {
        if (usbConnection == null) return false;
        stopStreaming();

        if (currentStandard != STD_ATSC3) {
            long initRes = endeavour.init(STD_ATSC3, 0);
            Log.i(TAG, "Endeavour ATSC 3.0 init result: " + initRes);
            currentStandard = STD_ATSC3;
        }

        long tuneRes = (plpIndex >= 0)
                ? endeavour.TunerDemod_Atsc3TuneSinglePlp(0, frequencyKHz, 6000, plpIndex)
                : endeavour.TunerDemod_Atsc3Tune(0, frequencyKHz, 6000, true);

        Log.i(TAG, "ATSC 3.0 tune (" + frequencyKHz + " kHz, PLP " + plpIndex + ") result: " + tuneRes);
        startStreaming();
        return tuneRes == 0;
    }

    public boolean tuneAtsc1(int frequencyKHz) {
        if (usbConnection == null) return false;
        stopStreaming();

        if (currentStandard != STD_ATSC1) {
            long initRes = endeavour.init(STD_ATSC1, 0);
            Log.i(TAG, "Endeavour ATSC 1.0 init result: " + initRes);
            currentStandard = STD_ATSC1;
        }

        int[] lockOut = new int[1];
        double[] rssiOut = new double[1];
        long tuneRes = endeavour.TunerDemod_Atsc1Tune(0, frequencyKHz, lockOut, rssiOut);

        Log.i(TAG, "ATSC 1.0 tune (" + frequencyKHz + " kHz) result: " + tuneRes
                + " lock=" + lockOut[0] + " rssi=" + rssiOut[0]);
        startStreaming();
        return tuneRes == 0;
    }

    public void startStreaming() {
        if (streaming.get() || usbConnection == null || epStreamIn == null) return;
        streaming.set(true);

        streamThread = new Thread(() -> {
            final byte[] buffer = new byte[65424];
            while (streaming.get() && usbConnection != null) {
                int bytesRead = usbConnection.bulkTransfer(epStreamIn, buffer, buffer.length, 500);
                if (bytesRead > 0 && callback != null) {
                    callback.onStreamData(buffer, bytesRead);
                }
            }
        }, "AdthStreamReader");
        streamThread.start();
    }

    public void stopStreaming() {
        streaming.set(false);
        if (streamThread != null) {
            try {
                streamThread.join(600);
            } catch (InterruptedException ignored) {
            }
            streamThread = null;
        }
    }

    public void close() {
        stopStreaming();
        if (currentStandard != -1) {
            try {
                endeavour.deinit(0);
            } catch (Throwable ignored) {
            }
            currentStandard = -1;
        }
        if (usbConnection != null) {
            if (usbInterface != null) {
                usbConnection.releaseInterface(usbInterface);
            }
            usbConnection.close();
            usbConnection = null;
        }
        usbInterface = null;
        currentDevice = null;
    }

    public void destroy() {
        close();
        try {
            context.unregisterReceiver(usbReceiver);
        } catch (IllegalArgumentException ignored) {
        }
    }
}
