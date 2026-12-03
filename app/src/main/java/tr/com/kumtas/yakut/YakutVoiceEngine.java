package tr.com.kumtas.yakut;
import android.media.*;
/** Owns a single PCM playback stream. Pause retains the current position. */
public final class YakutVoiceEngine implements AutoCloseable {
 private final Object lock=new Object();
 private AudioTrack track;
 private long generation;
 private boolean paused;
 private final java.util.concurrent.ExecutorService worker=java.util.concurrent.Executors.newSingleThreadExecutor();
 public void speak(float[] samples,int rate){
  if(samples==null||samples.length==0||rate<=0)return;
  final long token;
  synchronized(lock){stopLocked();token=generation;}
  worker.execute(()->{
   AudioTrack local=null;
   try{
    int min=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT);
    if(min<=0)return;
    local=new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(Math.max(min,4096)).setTransferMode(AudioTrack.MODE_STREAM).build();
    synchronized(lock){if(token!=generation)return;track=local;if(!paused)local.play();}
    float peak=0;for(float s:samples)if(Float.isFinite(s))peak=Math.max(peak,Math.abs(s));
    float gain=peak>0?Math.min(2f,0.85f/peak):1f;
    short[] pcm=new short[512];int pos=0;
    while(pos<samples.length){
     synchronized(lock){while(paused&&token==generation)lock.wait();if(token!=generation)return;}
     int n=Math.min(pcm.length,samples.length-pos);
     for(int i=0;i<n;i++){float s=samples[pos+i]*gain;pcm[i]=(short)(Math.max(-1f,Math.min(1f,s))*32767);}
     int written=local.write(pcm,0,n,AudioTrack.WRITE_NON_BLOCKING);
     if(written<0)return;if(written==0){Thread.sleep(5);continue;}pos+=written;
    }
    while(true){synchronized(lock){if(token!=generation)return;if(!paused&&Integer.toUnsignedLong(local.getPlaybackHeadPosition())>=samples.length)break;}Thread.sleep(10);}
   }catch(Exception e){android.util.Log.e("YakutVoice","Playback",e);}
   finally{if(local!=null){synchronized(lock){if(track==local)track=null;}try{local.stop();}catch(Exception ignored){}local.release();}}
  });
 }
 public boolean isPlaying(){synchronized(lock){return track!=null&&!paused;}}
 public void pause(){synchronized(lock){paused=true;if(track!=null)track.pause();}}
 public void resume(){synchronized(lock){paused=false;if(track!=null)track.play();lock.notifyAll();}}
 private void stopLocked(){generation++;paused=false;if(track!=null){try{track.pause();track.flush();}catch(Exception ignored){}track=null;}lock.notifyAll();}
 public void stop(){synchronized(lock){stopLocked();}}
 public void close(){stop();worker.shutdownNow();}
}
