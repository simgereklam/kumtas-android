package tr.com.kumtas.yakut;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaPlayer;
import android.media.AudioAttributes;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

public final class EmelPlayer {
    private final Context context;
    private MediaPlayer player;
    public EmelPlayer(Context context) { this.context=context.getApplicationContext(); }
    public synchronized boolean speak(String phrase) {
        stop();
        try {
            byte[] hash=MessageDigest.getInstance("SHA-256").digest(phrase.getBytes(StandardCharsets.UTF_8));
            StringBuilder name=new StringBuilder();
            for(int i=0;i<12;i++) name.append(String.format(java.util.Locale.ROOT,"%02x",hash[i]&255));
            try(AssetFileDescriptor fd=context.getAssets().openFd("yakut-sesler/"+name+".mp3")) {
                player=new MediaPlayer();
                player.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                player.setDataSource(fd.getFileDescriptor(),fd.getStartOffset(),fd.getLength());
                player.prepare();
                player.start();
                return true;
            }
        } catch(Exception e) { stop(); return false; }
    }
    public synchronized void pause() { if(player!=null && player.isPlaying()) player.pause(); }
    public synchronized void resume() { if(player!=null && player.getCurrentPosition()<player.getDuration()) player.start(); }
    public synchronized void stop() { if(player!=null){player.release();player=null;} }
}
