// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import net.djrtechnologies.x1probe.Signaling;

/** One read of the CXD6801. No previous-channel values are used to fill missing fields. */
final class SignalReport {
    static final int[] GI = {0,192,384,512,768,1024,1536,2048,2432,3072,3648,4096,4864};
    static final int[] DX = {3,4,6,8,12,16,24,32};
    static final String[] MOD = {"QPSK","NUQAM 16","NUQAM 64","NUQAM 256","NUQAM 1024","NUQAM 4096"};
    static final String[] FEC = {"BCH 16K","BCH 64K","CRC 16K","CRC 64K","LDPC 16K","LDPC 64K"};
    private static final String[] TI = {"No TI","CTI","HTI","Reserved"};
    final List<String[]> physical = new ArrayList<>(), pipes = new ArrayList<>();
    final String receiver;
    String wire;
    int bsid = -1;

    // The same read in sections, for a Broadcast Data Capacity style page ({label, value} each).
    final List<String[]> bootstrap = new ArrayList<>(), bootstrapPreamble = new ArrayList<>(), common = new ArrayList<>(), basicFields = new ArrayList<>(),
            detailFields = new ArrayList<>();
    final List<Plp> plps = new ArrayList<>();
    int syncState = -1;                     // 6: OFDM synced
    boolean bootstrapValid, basicValid, basicCrcOk, detailCrcOk;
    double[] basicThreshold, detailThreshold;   // {AWGN, Rayleigh} dB for this L1-Basic / L1-Detail mode

    /** One PLP: from L1-Detail when it decoded, else from the demodulator's own registers. */
    static final class Plp {
        int id;
        String lock = "Unselected", modulation = "—", codeRate = "—", fec = "—", layer = "Core", interleaving = "—";
        int cells = -1;
        boolean lls;
        double[] threshold;                 // {AWGN, Rayleigh} dB, A/327 ModCod required SNR, or null
    }

    SignalReport(int[] m, byte[] data) {
        receiver = String.format(Locale.US, "Sony 0x%03X  ·  IT930x %08X", m[1], m[2]);
        if (m[4] != 0) {
            syncState = m[5];
            row(physical, "Sync", "State " + m[5] + " / 6");
            if (m[6] != 0) {
                bootstrapValid = true;
                String bw = new String[]{"6 MHz","7 MHz","8 MHz",">8 MHz"}[m[7]];
                row(physical, "Bootstrap", bw + "  ·  Wake " + m[9] + (m[8] == 1 ? "  ·  BW mismatch" : ""));
                bootstrapFields(m);
                if (m[14] != 0) {
                    int mode = ((data[29] & 255) >> 5) + 1, f = (data[30] & 255) >> 5;
                    int fft = f == 1 ? 8 : f == 4 ? 16 : f == 5 ? 32 : 0;
                    int pilot = data[30] & 31, gi = data[31] & 15;
                    if (mode <= 5 && fft != 0 && pilot < 16 && gi > 0 && gi < GI.length) {
                        row(physical, "Preamble", fft + "K  ·  GI" + gi + "  ·  Dx " + DX[pilot/2] + "  ·  L1B mode " + mode);
                        preambleStructure(m[7], mode, fft, gi, DX[pilot/2]);
                        basicThreshold = l1BasicSnr(mode);
                    }
                }
            }
            if (m[10] != 0) {
                basicValid = true;
                byte[] regs = Arrays.copyOf(data, 29), basic = Signaling.basicData(regs);
                if (basic == null) { row(physical, "L1 Basic", "CRC failed"); row(basicFields, "CRC", "Failed"); }
                else {
                    if (m[11] != 0 && m[12] > 0 && m[13] == 0)
                        wire = Signaling.preamble(regs, Arrays.copyOfRange(data, 32, 32 + m[12]));
                    decode(basic, wire == null ? null : Arrays.copyOfRange(data, 32, 32 + m[12]), m);
                }
            }
        }
        if (pipes.isEmpty()) {
            for (int i = 0; i < m[3]; i++) {
                int at = 16 + i*5;
                row(pipes, "PLP " + m[at], m[at+1] == 0 ? "Acquiring" : "Locked  ·  "
                        + format(m[at+2], m[at+3], m[at+4]));
            }
        }
        if (plps.isEmpty()) {
            for (int i = 0; i < m[3]; i++) {
                int at = 16 + i*5;
                Plp p = new Plp();
                p.id = m[at];
                p.lock = m[at+1] == 0 ? "Acquiring" : "Locked";
                if (m[at+1] != 0) describe(p, m[at+2], m[at+3], m[at+4]);
                plps.add(p);
            }
        }
    }

    // A/322 baseband sample rate 0.384 x (N + 16) MHz, N = 2, 5, 8 for 6, 7, 8 MHz channels.
    private static final double[] SAMPLE_MHZ = {6.912, 8.064, 9.216};
    static final String[] L1_BASIC_MODCOD = {"QPSK 3/15 Type-A", "QPSK 3/15 Type-A", "QPSK 3/15 Type-A",
            "NUQAM 16 3/15 Type-A", "NUQAM 64 3/15 Type-A", "NUQAM 256 3/15 Type-A", "NUQAM 256 3/15 Type-A"};
    private static final int[] L1_BASIC_CELLS = {3820, 934, 484, 259, 163, 112, 69};

    /** A/321 bootstrap symbols 1-2 as this demodulator reports them, plus what the standard fixes. */
    private void bootstrapFields(int[] m) {
        int bw = m[7], ea = m[9];
        row(bootstrap, "Structure", "4 symbols  ·  2.000 ms  ·  6.144 Msps  ·  4.5 MHz");
        row(bootstrap, "System bandwidth", new String[]{"6 MHz", "7 MHz", "8 MHz", "Greater than 8 MHz"}[bw] + "  (code " + bw + ")");
        row(bootstrap, "Bandwidth difference", m[8] == 1 ? "Yes, post-bootstrap differs" : "No");
        row(bootstrap, "EA wake-up bits", ((ea >> 1) & 1) + " " + (ea & 1));
        row(bootstrap, "Emergency alert", ea == 0 ? "No wake-up" : "Wake-up active  ·  setting " + ea);
        row(bootstrap, "Baseband sample rate", bw < 3 ? String.format(Locale.US, "%.3f MHz  (A/322 for this bandwidth)", SAMPLE_MHZ[bw]) : "—");
        row(bootstrap, "Min. time to next frame", "Not reported by this tuner");
        row(bootstrap, "Sample rate coefficient", "Not reported by this tuner");
    }

    /** preamble_structure (bootstrap symbol 3), decoded into its A/322 Table H.1 parts. */
    private void preambleStructure(int bw, int mode, int fftK, int gi, int dx) {
        row(bootstrapPreamble, "FFT size", fftK + "K  ·  " + String.format(Locale.US, "%,d", fftK * 1024) + " points");
        double fs = bw < 3 ? SAMPLE_MHZ[bw] : Double.NaN;
        String giTime = Double.isNaN(fs) ? "" : String.format(Locale.US, "  ·  %.1f µs", GI[gi] / fs);
        row(bootstrapPreamble, "Guard interval", "GI" + gi + "  ·  " + GI[gi] + " samples" + giTime);
        row(bootstrapPreamble, "Pilot separation", "Dx " + dx);
        row(bootstrapPreamble, "L1-Basic FEC", "Mode " + mode + (mode <= 7 ? "  ·  " + L1_BASIC_MODCOD[mode - 1] : ""));
        if (mode <= 7) row(bootstrapPreamble, "L1-Basic cells", String.valueOf(L1_BASIC_CELLS[mode - 1]));
        if (!Double.isNaN(fs)) {
            int n = fftK * 1024;
            row(bootstrapPreamble, "Carrier spacing", String.format(Locale.US, "%.3f Hz", fs * 1e6 / n));
            row(bootstrapPreamble, "Preamble symbol", String.format(Locale.US, "%.1f µs  ·  %,d samples", (n + GI[gi]) / fs, n + GI[gi]));
        }
    }

    private static void describe(Plp p, int mod, int rate, int fec) {
        if (mod >= 0 && mod < MOD.length) p.modulation = MOD[mod];
        if (rate >= 0 && rate <= 11) p.codeRate = (rate + 2) + "/15";
        if (fec >= 0 && fec < FEC.length) p.fec = FEC[fec];
        p.threshold = plpSnr(mod, rate, fec);
    }

    // ---------------------------------------------------------------- required SNR
    // The database Broadcast Data Capacity bundles (ATSC3L1.swift, ATSC3SNRDatabase).

    // L1-Basic modes 1..7 (A/322 preamble L1-Basic FEC modes): QPSK..NUC_256 3/15 Type-A.
    private static final double[][] L1_BASIC = {{-9.2,-9.0},{-2.7,-1.8},{1.0,2.8},{5.4,7.5},{9.9,12.3},null,null};
    // L1-Detail modes 1..7: 6/15 Type-B, QPSK, QPSK, QPSK, 16QAM, 64QAM, 256QAM, 256QAM.
    private static final double[][] L1_DETAIL = {{-7.8,-7.5},{-1.4,-0.3},{1.5,3.3},{6.1,8.3},{10.2,12.9},{15.8,18.6},{22.5,27.2}};
    static final String[] L1_DETAIL_MODCOD = {"QPSK 6/15","QPSK 6/15","QPSK 6/15","NUQAM 16 6/15","NUQAM 64 6/15","NUQAM 256 6/15","NUQAM 256 6/15"};

    // ATSC A/327 ModCod required SNR, Tables 4.3-4.6 (A/327:2026-04, carried into 2026-08).
    // Rows QPSK, 16QAM, 64QAM, 256QAM, 1024QAM, 4096QAM; columns code rate 2/15 .. 13/15.
    private static final double N = Double.NaN;
    private static final double[][] AWGN_LONG = {
        {-6.23,-4.32,-2.89,-1.70,-0.54,0.30,1.16,1.97,2.77,3.60,4.49,5.53},
        {-2.73,-0.25,1.46,2.82,4.21,5.21,6.30,7.32,8.36,9.50,10.57,11.83},
        {-0.26,2.27,4.15,5.96,7.66,8.92,10.31,11.55,12.88,14.28,15.57,17.03},
        {1.60,4.30,6.57,8.53,10.61,12.10,13.91,15.55,17.13,18.76,20.44,22.22},
        {3.23,6.17,8.77,11.07,13.46,15.30,17.46,19.45,21.35,23.43,25.52,27.62},
        {4.58,7.85,10.73,13.45,16.04,18.22,20.69,23.05,25.55,28.11,30.34,32.83}};
    private static final double[][] AWGN_SHORT = {
        {-5.55,-3.73,-2.32,-1.30,-0.33,0.56,1.38,2.20,2.94,3.82,4.70,5.76},
        {-2.15,0.35,1.99,3.16,4.45,5.51,6.51,7.58,8.59,9.74,10.81,12.09},
        {0.35,2.85,4.65,6.30,7.93,9.29,10.56,11.83,13.13,14.52,15.86,17.33},
        {2.27,4.78,7.19,8.93,10.91,12.57,14.25,15.80,17.45,19.08,20.78,22.55},
        {N,N,N,N,N,N,N,N,N,N,N,N}, {N,N,N,N,N,N,N,N,N,N,N,N}};
    private static final double[][] RAYLEIGH_LONG = {
        {-5.72,-3.62,-1.97,-0.55,0.86,1.95,3.16,4.35,5.62,7.05,8.76,10.97},
        {-1.84,0.81,2.69,4.32,5.98,7.21,8.63,9.94,11.40,12.78,14.60,16.85},
        {0.86,3.61,5.88,7.74,9.72,11.10,12.75,14.25,15.81,17.44,19.39,21.82},
        {2.89,5.97,8.46,10.59,12.92,14.58,16.54,18.23,20.06,21.94,24.01,26.62},
        {4.65,8.04,10.85,13.25,15.91,17.84,20.13,22.34,24.47,26.61,28.82,31.59},
        {6.23,9.83,12.95,15.75,18.79,21.03,23.67,26.37,28.64,31.18,33.82,36.54}};
    private static final double[][] RAYLEIGH_SHORT = {
        {-5.06,-2.97,-1.36,-0.08,1.15,2.30,3.44,4.70,5.97,7.46,9.15,11.56},
        {-1.14,1.45,3.41,4.78,6.27,7.58,8.96,10.28,11.73,13.22,14.97,17.44},
        {1.60,4.30,6.55,8.29,10.05,11.54,13.09,14.62,16.20,17.87,19.82,22.44},
        {3.60,6.79,9.32,11.16,13.29,15.15,16.95,18.64,20.50,22.40,24.54,27.23},
        {N,N,N,N,N,N,N,N,N,N,N,N}, {N,N,N,N,N,N,N,N,N,N,N,N}};

    /** {AWGN, Rayleigh} dB for a PLP's modulation, code rate and FEC type (even: 16K LDPC), or null. */
    static double[] plpSnr(int mod, int rate, int fec) {
        if (mod < 0 || mod > 5 || rate < 0 || rate > 11 || fec < 0 || fec > 5) return null;
        boolean shortCode = fec % 2 == 0;
        double a = (shortCode ? AWGN_SHORT : AWGN_LONG)[mod][rate], r = (shortCode ? RAYLEIGH_SHORT : RAYLEIGH_LONG)[mod][rate];
        return Double.isNaN(a) || Double.isNaN(r) ? null : new double[]{a, r};
    }

    static double[] l1BasicSnr(int mode) { return mode >= 1 && mode <= 7 ? L1_BASIC[mode - 1] : null; }

    static double[] l1DetailSnr(int mode) { return mode >= 1 && mode <= 7 ? L1_DETAIL[mode - 1] : null; }

    /** "3.2 dB to spare" or "needs +4.1 dB" for a received SNR against a required one. */
    static String margin(double snr, double required) {
        double d = snr - required;
        return d >= 0 ? String.format(Locale.US, "%.1f dB to spare", d) : String.format(Locale.US, "needs +%.1f dB", -d);
    }

    private static String format(int mod, int rate, int fec) {
        if (mod < 0 || mod >= MOD.length || rate < 0 || rate > 11 || fec < 0 || fec >= FEC.length) return "Mode unavailable";
        return MOD[mod] + "  ·  " + (rate+2) + "/15  ·  " + FEC[fec];
    }

    private static void row(List<String[]> rows, String key, String text) { rows.add(new String[]{key, text}); }

    private static final class Bits {
        final byte[] data;
        int at;
        Bits(byte[] data) { this.data = data; }
        int read(int n) {
            if (at+n > data.length*8-32) throw new IllegalArgumentException("Truncated L1");
            int v = 0;
            for (int i=0; i<n; i++,at++) v = (v<<1) | ((data[at/8] >> (7-at%8)) & 1);
            return v;
        }
        void skip(int n) { read(n); }
    }

    private static final class Subframe {
        final int mimo, miso, fft, gi, symbols, pilot, boost, sbs;
        Subframe(Bits b) {
            mimo=b.read(1); miso=b.read(2); fft=b.read(2); b.skip(3); gi=b.read(4);
            symbols=b.read(11)+1; pilot=b.read(5); boost=b.read(3); sbs=b.read(2);
        }
        int samples() { return fft < 3 && gi > 0 && gi < GI.length ? (8192<<fft)+GI[gi] : 0; }
        String description() {
            return (fft < 3 ? (8<<fft)+"K" : "—") + "  ·  GI" + gi
                    + (gi > 0 && gi < GI.length ? " / " + GI[gi] : "") + "  ·  " + symbols + " symbols";
        }
        String pilots() {
            return (pilot < 16 ? "SP" + DX[pilot/2] + "_" + (pilot%2 == 0 ? 2 : 4) : "—")
                    + "  ·  Boost " + boost + (mimo == 1 ? "  ·  MIMO" : miso != 0 ? "  ·  MISO " + miso : "  ·  SISO");
        }
    }

    // A/322 Tables 9.2, 9.8 and 9.9, following ATSC3L1.swift.
    private void decode(byte[] basic, byte[] detail, int[] m) {
        Bits b = new Bits(basic);
        int v=b.read(3); b.skip(1); int lls=b.read(1), time=b.read(2), ret=b.read(1), papr=b.read(2);
        int aligned=b.read(1), ticks=b.read(aligned == 0 ? 10 : 16), extra=b.read(aligned == 0 ? 13 : 7);
        int n=b.read(8)+1, pre=b.read(3)+1, preCarriers=b.read(3), tag=b.read(2);
        int size=b.read(13), mode=b.read(3)+1, parity=b.read(2), cells=b.read(19);
        int at=b.at;
        Subframe first=new Subframe(b);
        Bits rc=new Bits(basic); rc.at=at+5; int firstCarriers=rc.read(3);
        basicCrcOk = true;
        row(common,"FFT",first.fft < 3 ? (8<<first.fft)+"K" : "—");
        row(common,"Guard interval","GI"+first.gi+(first.gi > 0 && first.gi < GI.length ? " / "+GI[first.gi]+" samples" : ""));
        row(common,"Reduced carriers",String.valueOf(firstCarriers));
        row(common,"Pilot pattern",first.pilot < 16 ? "SP"+DX[first.pilot/2]+"_"+(first.pilot%2 == 0 ? 2 : 4) : "—");
        row(common,"Pilot boost",String.valueOf(first.boost));
        row(common,"Subframe symbols",String.valueOf(first.symbols));
        row(common,"MIMO / MISO",(first.mimo == 1 ? "yes" : "no")+" / "+(first.miso == 0 ? "no" : "yes"));
        row(common,"SBS","first "+((first.sbs & 2) != 0 ? "yes" : "no")+", last "+((first.sbs & 1) != 0 ? "yes" : "no"));
        row(basicFields,"Version",String.valueOf(v));
        row(basicFields,"L1-Detail size",size+" bytes");
        row(basicFields,"L1-Detail cells",String.format(Locale.US,"%,d",cells));
        row(basicFields,"L1-Detail FEC","Mode "+mode);
        row(basicFields,"Additional parity",parity == 0 ? "K=0 (none)" : "K="+parity);
        row(basicFields,"Content tag",String.valueOf(tag));
        row(basicFields,"LLS",lls == 1 ? "Present" : "Not present");
        row(basicFields,"Frame",aligned == 0 ? "Time-aligned  ·  "+(ticks*5)+" ms" : "Symbol-aligned");
        row(basicFields,"Time info",new String[]{"None","ms","µs","ns"}[time]);
        row(basicFields,"Return channel",ret == 1 ? "Yes" : "No");
        row(basicFields,"Subframes",String.valueOf(n));
        row(basicFields,"Preamble symbols",String.valueOf(pre));
        row(basicFields,"Preamble carriers",String.valueOf(preCarriers));
        row(basicFields,"PAPR",new String[]{"None","Tone reservation","ACE","Tone reservation + ACE"}[papr]);
        detailThreshold = l1DetailSnr(mode);
        row(detailFields,"Mode (from L1 Basic)","Mode "+mode);
        if (mode <= 7) row(detailFields,"Modulation / rate",L1_DETAIL_MODCOD[mode-1]);
        row(detailFields,"Cells",String.format(Locale.US,"%,d",cells));
        row(detailFields,"CRC",detail != null ? "OK" : m[11]==0 ? "Waiting" : m[12]==0 ? "Reading" : "CRC / size mismatch");
        row(physical,"L1 Basic","v"+v+"  ·  CRC OK  ·  "+pre+" preamble symbols"+(lls==1 ? "  ·  LLS" : ""));
        row(physical,"Frame", (aligned==0 ? (ticks*5)+" ms" : "Symbol-aligned")+"  ·  "+n+" subframe"+(n==1?"":"s"));
        row(physical,"First subframe",first.description());
        row(physical,"Pilots",first.pilots());
        row(physical,"L1 Detail", size+" B  ·  Mode "+mode+"  ·  "+(detail!=null ? "CRC OK" :
                m[11]==0 ? "Waiting" : m[12]==0 ? "Reading" : "CRC / size mismatch"));
        row(physical,"Detail coding",cells+" cells  ·  Parity "+parity);
        if (detail == null || v > 1) return;
        try {
            Bits r=new Bits(detail);
            int version=r.read(4), rf=r.read(3);
            r.skip(rf*19);
            if (time!=0) r.skip(42+10*(time-1));
            long samples=(long)first.samples()*pre + extra;
            boolean valid=first.samples()>0;
            for(int i=0; i<n; i++) {
                Subframe sf=i==0 ? first : new Subframe(r);
                valid &= sf.samples()>0;
                samples+=(long)sf.samples()*sf.symbols;
                if(n>1) { r.skip(1); row(pipes,"Subframe "+i,sf.description()+"\n"+sf.pilots()); }
                r.skip(1);
                if(sf.sbs!=0) r.skip(13);
                int count=r.read(6)+1;
                for(int j=0; j<count; j++) pipe(r,rf,sf.mimo,m);
            }
            if(version>=1) bsid=r.read(16);
            detailCrcOk = true;
            row(physical, "Network", "L1D v"+version+(bsid>=0?"  ·  BSID "+bsid:"")+"  ·  "+(rf+1)+" RF");
            row(detailFields,"Version",String.valueOf(version));
            row(detailFields,"RFs",String.valueOf(rf+1));
            row(detailFields,"BSID",bsid >= 0 ? String.valueOf(bsid) : "Not signaled");
            if (aligned==1 && valid && m[6]!=0 && m[7]<3) {
                double ms=2.0+samples/((18+3*m[7])*384.0);
                row(physical,"Frame estimate",String.format(Locale.US,"%.3f ms",ms));
            }
        } catch(IllegalArgumentException truncated) {
            pipes.clear();
            plps.clear();
            row(physical,"PLP layout","Unsupported");
        }
    }

    private void pipe(Bits r, int rf, int mimo, int[] m) {
        int id=r.read(6), lls=r.read(1), layer=r.read(2);
        r.skip(24); int cells=r.read(24); r.skip(2);
        int fec=r.read(4), mod=-1, rate=-1;
        if(fec<=5) { mod=r.read(4); rate=r.read(4); }
        int ti=r.read(2);
        if(ti==0) r.skip(15); else if(ti==1) r.skip(22);
        if(rf>0) { int bonds=r.read(3); if(bonds>0) r.skip(2+3*(bonds+1)); }
        if(mimo==1) r.skip(3);
        String layerLabel="Core", tiLabel=TI[ti];
        if(layer==0) {
            if(r.read(1)!=0) r.skip(38);
            if((ti==1||ti==2) && mod==0 && r.read(1)!=0) tiLabel+=" extended";
            if(ti==1) r.skip(14);
            if(ti==2) { int inter=r.read(1), blocks=r.read(4); r.skip(24+(inter==1?12*blocks:0)+1); }
        } else {
            int injection=r.read(5);
            layerLabel="Enhanced"+(injection==31 ? "" : " "+(injection<=10?injection/2.0:injection-5)+" dB");
        }
        String lock="Unselected";
        for(int k=0;k<m[3];k++) if(m[16+5*k]==id) lock=m[17+5*k]==1?"Locked":"Acquiring";
        row(pipes,"PLP "+id+"  ·  "+lock,format(mod,rate,fec)+"\n"+layerLabel+"  ·  "+tiLabel+"  ·  "+cells+" cells"+(lls==1?"  ·  LLS":""));
        Plp p=new Plp();
        p.id=id; p.lock=lock; p.lls=lls==1; p.cells=cells; p.layer=layerLabel; p.interleaving=tiLabel;
        describe(p,mod,rate,fec);
        plps.add(p);
    }
}
