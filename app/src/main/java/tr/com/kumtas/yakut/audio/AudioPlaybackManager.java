package tr.com.kumtas.yakut.audio;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
public final class AudioPlaybackManager {
 private final Context context;
 private MediaPlayer player;
 private boolean prepared,paused;
 public AudioPlaybackManager(Context c){context=c.getApplicationContext();}
 public boolean playAsset(String path){cancel();try(AssetFileDescriptor fd=context.getAssets().openFd(path)){MediaPlayer p=new MediaPlayer();player=p;p.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());p.setDataSource(fd.getFileDescriptor(),fd.getStartOffset(),fd.getLength());p.setOnPreparedListener(m->{if(player==m){prepared=true;if(!paused)m.start();}});p.setOnCompletionListener(m->{if(player==m)cancel();});p.setOnErrorListener((m,w,e)->{if(player==m)cancel();return true;});p.prepareAsync();return true;}catch(Exception e){cancel();android.util.Log.e("YakutMP3",path,e);return false;}}
 public void pause(){paused=true;if(player!=null&&prepared&&player.isPlaying())player.pause();}
 public void resume(){paused=false;if(player!=null&&prepared&&!player.isPlaying())player.start();}
 public boolean isPlaying(){return player!=null&&prepared&&player.isPlaying();}
 public void cancel(){MediaPlayer p=player;player=null;prepared=false;paused=false;if(p!=null)p.release();}
}
