import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.AudioManager;

public class TestRec {
    public static void main(String[] args) throws Exception {
        int sr = 16000;
        int secs = Integer.parseInt(args.length > 0 ? args[0] : "30");
        String tag = args.length > 1 ? args[1] : "A";
        int src = MediaRecorder.AudioSource.MIC;
        int min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO,
                                              AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord r = new AudioRecord(src, sr, AudioFormat.CHANNEL_IN_MONO,
                                        AudioFormat.ENCODING_PCM_16BIT, min * 2);
        short[] buf = new short[1600];
        r.startRecording();
        System.out.println(tag + " start state=" + r.getRecordingState());
        long t0 = System.currentTimeMillis();
        int zeroRuns = 0;
        for (int s = 0; s < secs; s++) {
            long tot = 0; int nz = 0; int n = 0;
            long deadline = System.currentTimeMillis() + 1000;
            while (System.currentTimeMillis() < deadline) {
                int k = r.read(buf, 0, buf.length);
                if (k > 0) {
                    n += k;
                    for (int i = 0; i < k; i++) { tot += Math.abs((int) buf[i]); if (buf[i] != 0) nz++; }
                }
                if (System.currentTimeMillis() >= deadline) break;
            }
            double rms = n > 0 ? Math.sqrt((double) (tot * tot) / (n * n)) : 0.0;
            double zeroFrac = n > 0 ? 1.0 - (double) nz / n : 1.0;
            String silenced = "n/a";
            try {
                android.media.AudioRecordingConfiguration c = r.getActiveRecordingConfiguration();
                if (c != null) silenced = String.valueOf(c.isClientSilenced());
            } catch (Throwable t) { silenced = "err:" + t.getClass().getSimpleName(); }
            if (zeroFrac > 0.999) zeroRuns++;
            System.out.println(tag + " t=" + s + "s rms=" + String.format("%.1f", rms)
                + " zeroFrac=" + String.format("%.3f", zeroFrac)
                + " silenced=" + silenced + " zeroRuns=" + zeroRuns);
        }
        r.stop(); r.release();
        System.out.println(tag + " done zeroRuns=" + zeroRuns);
    }
}
