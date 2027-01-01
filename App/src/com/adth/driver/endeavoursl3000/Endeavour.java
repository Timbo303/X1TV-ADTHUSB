package com.adth.driver.endeavoursl3000;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.hardware.usb.UsbConstants;
import android.util.Log;

public class Endeavour {

    static {
        System.loadLibrary("endeavour-sl3000-jni");
    }

    private static final String TAG = "EndeavourBridge";
    private static Endeavour instance;
    private static int activeStd = -1;

    private UsbDeviceConnection usbConnection;
    private UsbEndpoint bulkOutEndpoint;
    private UsbEndpoint bulkInEndpoint;
    private int usbTimeoutMs = 1000;

    public Endeavour() {
    }

    public void setUsbConnection(UsbDeviceConnection connection, UsbEndpoint epOut, UsbEndpoint epIn) {
        this.usbConnection = connection;
        this.bulkOutEndpoint = epOut;
        this.bulkInEndpoint = epIn;
    }

    // =========================================================================
    // Static Bridge Helpers Called by App/jni/adth_mate.c
    // =========================================================================

       private static int loadMode = 0;


    private static long initWithRetry(int tvStd) {
        if (instance == null) return -1L;
        long res = instance.init(tvStd, loadMode);
        Log.i(TAG, "init(tvStd=" + tvStd + ", loadMode=" + loadMode + ") -> " + res);
        if (res == 999L) {
            instance.deinit(tvStd);
            loadMode = 1;
            res = instance.init(tvStd, loadMode);
            Log.i(TAG, "retry init(tvStd=" + tvStd + ", loadMode=" + loadMode + ") -> " + res);
        }
        if (res == 0L) {
            instance.IT9300_simplePidFilter_ResetPidTable(0, 0);
            int words = (188 * 32) / 4;
            int[] sz = new int[]{ words & 0xff, (words >> 8) & 0xff };
            instance.IT9300_writeRegisters(0, 0xdd88, 2, sz);
            instance.IT9300_writeRegisters(0, 0xdd8a, 2, sz);
            activeStd = tvStd;
        }
        return res;
    }

    public static synchronized int bridgeOpen(int fd) {
        if (instance == null) {
            instance = new Endeavour();
        }
        // Start in ATSC 3.0 mode (tvStd = 0)
        long res = initWithRetry(0);
        Log.i(TAG, "bridgeOpen fd=" + fd + " res=" + res);
        return (res == 0L) ? 1 : 0;
    }

    public static synchronized void bridgeClose() {
        if (instance != null) {
            instance.deinit(activeStd >= 0 ? activeStd : 0);
            instance = null;
            activeStd = -1;
        }
    }

    public static synchronized int bridgeTune(int hz, int standard, int[] plps, int plpCount) {
        if (instance == null) return -1;
        int freqKHz = hz / 1000;
        long res = -1;
                if (standard == 3) { // X1_STD_ATSC3 -> tvStd = 0
            if (activeStd != 0) {
                if (activeStd >= 0) instance.deinit(activeStd);
                initWithRetry(0);
            }
            int[] out = new int[]{-100};
            int[] targetPlps = new int[]{0, 1, 2, 3};
            if (plpCount > 0 && plps != null) {
                for (int i = 0; i < Math.min(4, plpCount); i++) targetPlps[i] = plps[i];
            }
            res = instance.TunerDemod_Atsc3TuneMultiPlp(0, freqKHz, 6000, targetPlps, 4, out);
        } else if (standard == 1) { // X1_STD_ATSC1 -> tvStd = 1
            if (activeStd != 1) {
                if (activeStd >= 0) instance.deinit(activeStd);
                initWithRetry(1);
            }
            int[] lock = new int[]{-100};
            double[] rssi = new double[]{0.0};
            res = instance.TunerDemod_Atsc1Tune(0, freqKHz, lock, rssi);
        }
        Log.i(TAG, "bridgeTune freqKHz=" + freqKHz + " std=" + standard + " res=" + res);
        return 0;
    }



    public static synchronized int bridgeSelectPlps(int[] plps, int plpCount) {
        if (instance == null || plps == null || plpCount <= 0) return -1;
        return (int) instance.TunerDemod_Atsc3SetPLP(0, plps, plpCount);
    }

        private static long lastStatusMs = 0;
    private static int lastStatusStd = -1;
    private static final double[] cachedStatus = new double[7];

    /**
     * Fills out[0]=locked (0/1), out[1]=snrValid, out[2]=snrDb, out[3]=rssiValid, out[4]=rssiDbm, out[5]=perValid, out[6]=per
     */
    public static synchronized int bridgeStatus(int standard, double[] out) {
        if (instance == null || out == null || out.length < 7) return -1;
        long now = android.os.SystemClock.elapsedRealtime();
        if (standard == lastStatusStd && cachedStatus[0] > 0 && (now - lastStatusMs) < 3000L) {
            System.arraycopy(cachedStatus, 0, out, 0, 7);
            return 0;
        }
        lastStatusMs = now;
        lastStatusStd = standard;

        if (standard == 3) {
            double[] rssi = new double[1];
            boolean[] lockFlags = new boolean[8];
            boolean[] plpValid = new boolean[1];
            double[] snr = new double[1];
            int[] agcGain = new int[4];
            int[] bbRms = new int[1];
            long[] ber = new long[1];
            double[] per = new double[1];
            int[] resync = new int[1];

            long r = instance.TunerDemod_Atsc3GetStatus(
                    0, rssi, lockFlags, plpValid, snr, agcGain, bbRms, ber, per, resync);

            boolean locked = lockFlags[0] || lockFlags[1] || lockFlags[2]
                    || lockFlags[3] || lockFlags[4] || lockFlags[5] || lockFlags[6];

            double realSnr = (per[0] > 50.0) ? (per[0] / 10.0) : per[0];
            double realRssi = (snr[0] != 0.0) ? snr[0] : rssi[0];

            Log.d(TAG, String.format(java.util.Locale.US,
                    "Atsc3Status r=%d rf=%b l1b=%b l1d=%b plp0=%b plp1=%b snr=%.2f rssi=%.1f",
                    r, lockFlags[0], lockFlags[1], lockFlags[2], lockFlags[3], lockFlags[4],
                    realSnr, realRssi));

            out[0] = locked ? 1.0 : 0.0;
            out[1] = (locked && realSnr > 0.0) ? 1.0 : 0.0;
            out[2] = realSnr;
            out[3] = (realRssi != 0.0) ? 1.0 : 0.0;
            out[4] = realRssi;
            out[5] = locked ? 1.0 : 0.0;
            out[6] = 0.0;
            System.arraycopy(out, 0, cachedStatus, 0, 7);
            return 0;
        } else if (standard == 1) {
            double[] rssi = new double[1], snr = new double[1], ber = new double[1], per = new double[1];
            boolean[] demodLock = new boolean[1], tsLock = new boolean[1];
            int[] sigDet = new int[1], resync = new int[1];

            long r = instance.TunerDemod_Atsc1GetStatus(
                    0, rssi, demodLock, tsLock, snr, ber, per, sigDet, resync);

            boolean locked = demodLock[0] || tsLock[0];
            Log.d(TAG, String.format(java.util.Locale.US,
                    "Atsc1Status r=%d demod=%b ts=%b snr=%.2f rssi=%.1f",
                    r, demodLock[0], tsLock[0], snr[0], rssi[0]));

            out[0] = locked ? 1.0 : 0.0;
            out[1] = (locked && snr[0] != 0.0) ? 1.0 : 0.0;
            out[2] = snr[0];
            out[3] = (rssi[0] != 0.0) ? 1.0 : 0.0;
            out[4] = rssi[0];
            out[5] = 0.0;
            out[6] = 0.0;
            System.arraycopy(out, 0, cachedStatus, 0, 7);
            return 0;
        }
        return -1;
    }




    // =========================================================================
    // C++ -> Java USB Callbacks (Invoked by libendeavour-sl3000-jni.so)
    // =========================================================================
    public static synchronized void attachUsb(UsbDevice device, UsbDeviceConnection conn) {
        if (instance == null) {
            instance = new Endeavour();
        }
        if (device == null || conn == null || device.getInterfaceCount() == 0) return;

        UsbInterface intf = device.getInterface(0);
        conn.claimInterface(intf, true);

        UsbEndpoint epOut = null;
        UsbEndpoint epIn = null;
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                epOut = ep;
            } else if (ep.getDirection() == UsbConstants.USB_DIR_IN && ep.getEndpointNumber() == 1) {
                epIn = ep;
            }
        }
        instance.setUsbConnection(conn, epOut, epIn);
        Log.i(TAG, "attachUsb: claimed interface, epOut=" + (epOut != null ? epOut.getAddress() : -1)
                + " epIn=" + (epIn != null ? epIn.getAddress() : -1));
    }

    public static synchronized long busTx(int length, byte[] data) {
        if (instance == null || instance.usbConnection == null || instance.bulkOutEndpoint == null) {
            return -1L;
        }
        int transferred = instance.usbConnection.bulkTransfer(instance.bulkOutEndpoint, data, length, instance.usbTimeoutMs);
        return (transferred == length) ? 0L : -1L;
    }

    public static synchronized long busRx(int length, byte[] data) {
        if (instance == null || instance.usbConnection == null || instance.bulkInEndpoint == null) {
            return -1L;
        }
        int transferred = instance.usbConnection.bulkTransfer(instance.bulkInEndpoint, data, length, instance.usbTimeoutMs);
        return (transferred == length) ? 0L : -1L;
    }



    // =========================================================================
    // Native JNI Methods (Registered in libendeavour-sl3000-jni.so)
    // =========================================================================

    public native long init(int tvStandard, int loadMode);
    public native long deinit(int deviceIndex);
    public native String testJ2CString();
    public native void testC2JCallback();

    public native long TunerDemod_Atsc3DetectConnection(
            int id, int frequencyKHz, int symbolRate, int[] out1, int[] out2);

    public native long TunerDemod_Atsc3TuneSinglePlp(
            int id, int frequencyKHz, int symbolRate, int plpIndex);

    public native long TunerDemod_Atsc3TuneMultiPlp(
            int id, int frequencyKHz, int symbolRate, int[] plpIds, int plpCount, int[] outStatus);

    public native long TunerDemod_Atsc3Tune(
            int id, int frequencyKHz, int bandwidthKHz, boolean autoPlp);

    public native long TunerDemod_Atsc3SetPLP(
            int id, int[] plpIds, int plpCount);

    public native long TunerDemod_Atsc3GetPlPIdInfo(int id, long[] plpIdInfo);
    public native long TunerDemod_Atsc3GetPlPLlsInfo(int id, long[] plpLlsInfo);
    public native long TunerDemod_Atsc3GetPlPCtiInfo(int id, long[] plpCtiInfo);

    public native long TunerDemod_Atsc3GetStatus(
            int id,
            double[] rssi,
            boolean[] demodLock,
            boolean[] plpLock,
            double[] snr,
            int[] agcGain,
            int[] bbRms,
            long[] ber,
            double[] per,
            int[] resyncCount);

    public native long TunerDemod_Atsc1Tune(
            int id, int frequencyKHz, int[] outLock, double[] outRssi);

    public native long TunerDemod_Atsc1GetStatus(
            int id,
            double[] rssi,
            boolean[] demodLock,
            boolean[] tsLock,
            double[] snr,
            double[] ber,
            double[] per,
            int[] signalDetect,
            int[] resyncCount);

    public native long Demod_Atsc1WriteRegisters(int id, int regAddr, int length, byte[] data);
    public native long Demod_Atsc1ReadRegisters(int id, int regAddr, int length, byte[] data);
    public native long Demod_GetLoadMode(int id);
    public native String Demod_GetDongleFirmwareVersion();
    public native String Demod_GetAppFirmwareVersion(int id);

    public native long IT9300_writeRegisters(int chip, int regAddr, int length, int[] data);
    public native long IT9300_writeRegister(int chip, int regAddr, int value);
    public native long IT9300_writeEepromValues(int chip, int addr, int length, int[] data);
    public native long IT9300_writeRegisterBits(int chip, int regAddr, int position, int length, int value);

    public native long IT9300_readRegisters(int chip, int regAddr, int length, int[] data);
    public native long IT9300_readRegister(int chip, int regAddr, int[] value);
    public native long IT9300_readEepromValues(int chip, int addr, int length, int[] data);
    public native long IT9300_readRegisterBits(int chip, int regAddr, int position, int length, int[] value);

    public native long IT9300_setInTsPktLen(int chip, int pktLen);
    public native long IT9300_setSyncByteMode(int chip, int mode);
    public native long IT9300_setTagMode(int chip, int mode);
    public native long IT9300_setPidRemapMode(int chip, int mode);
    public native long IT9300_enableTsPort(int chip, int port);
    public native long IT9300_disableTsPort(int chip, int port);
    public native long IT9300_setInTsType(int chip, int tsType);
    public native long IT9300_enPidFilterAT(int chip, int index, int mode);
    public native long IT9300_disPidFilterAT(int chip, int index, int mode);
    public native long IT9300_enPidFilter(int chip, int mode);
    public native long IT9300_setExternalclock(int chip, boolean enable);
    public native long IT9300_setNullpacket(int chip, boolean enable);
    public native long IT9300_modigyTEIerror(int chip, boolean enable);
    public native long IT9300_setIgnoreFail(int chip, boolean enable);
    public native long IT9300_setOutputTsType(int chip, int tsType);
    public native long IT9300_setOutputclock(int chip, int clock);
    public native long IT9300_settestmode(int chip, int mode, int param);
    public native long IT9300_setDataRate(int chip, int port, int rate);
public native long IT9300_writeGenericRegisters(int chip, int slaveAddr, int regAddr, int length, int[] data);
public native long IT9300_readGenericRegisters(int chip, int slaveAddr, int regAddr, int length, int[] data);
public native long IT9300_readGenericRegistersExtend(
int chip, int slaveAddr, int regAddrLen, int regAddr, int writeLen, int[] writeData, int readLen, int[] readData);
public native long IT9300_extI2C_write(int chip, int slaveAddr, int regAddrLen, int regAddr, int[] data);
public native long IT9300_extI2C_read(int chip, int slaveAddr, int regAddrLen, int regAddr, int[] data);
public native long IT9300_getIrCode(int chip, int[] irCode);
public native long IT9300_reboot(int chip);
public native long IT9300_setUARTBaudrate(int chip, int baudrate);
public native long IT9300_sentUARTData(int chip, int length, int[] data);
public native long IT9300_SetSuspend(int chip);
public native long IT9300_SetSuspendback(int chip);
public native long IT9300_setTsEncryptKey(int chip, int[] key);
public native long IT9300_setTsEncrypt(int chip, boolean enable);
public native long IT9300_simplePidFilter_AddPid(int chip, int index, int pid, int mode);
public native long IT9300_simplePidFilter_RemovePid(int chip, int index, int pid);
public native long IT9300_simplePidFilter_ResetPidTable(int chip, int index);
public native long IT9300_simplePidFilter_DumpPidTable(int chip, int index, int[] pids, int[] modes, int[] count);
public native long IT9300_simplePidFilter_SetMode(int chip, int index, int mode);
}
