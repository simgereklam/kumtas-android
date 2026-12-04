package tr.com.kumtas.yakut.stt;
import android.content.Context;
import android.os.SystemClock;
import java.io.*;
import java.util.concurrent.*;
public final class WhisperRecognizer {
 public interface LoadListener {void onLoaded(boolean ready,long elapsedMs);}
 public interface ResultListener {void onTranscript(String text,long elapsedMs);}
 private final Context context;
 private final ExecutorService worker=Executors.newSingleThreadExecutor();
 private volatile boolean ready,closed;
 private static final boolean available;
 static {boolean ok=false;try{System.loadLibrary("yakut_whisper");ok=true;}catch(UnsatisfiedLinkError e){android.util.Log.e("YakutWhisper","Native library unavailable",e);}available=ok;}
 public WhisperRecognizer(Context c){context=c.getApplicationContext();}
 public boolean isModelReady(){return ready&&!closed;}
 public synchronized void loadModelAsync(String asset,LoadListener listener){if(closed)return;worker.execute(()->{long t=SystemClock.elapsedRealtime();boolean ok=false;try{if(available&&!closed){File dir=new File(context.getFilesDir(),"whisper");if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Model directory");File dst=new File(dir,new File(asset).getName());if(!dst.isFile()||dst.length()==0){File tmp=new File(dst.getPath()+".part");try(InputStream in=context.getAssets().open(asset);OutputStream out=new FileOutputStream(tmp)){byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}if(!tmp.renameTo(dst))throw new IOException("Model rename");}if(!closed)ok=nativeInitModel(dst.getAbsolutePath());}}catch(Exception|LinkageError e){android.util.Log.e("YakutWhisper","Model load",e);}ready=ok&&!closed;if(listener!=null&&!closed)listener.onLoaded(ready,SystemClock.elapsedRealtime()-t);});}
 public synchronized void transcribeAsync(short[] pcm,ResultListener listener){if(!isModelReady()||pcm==null||pcm.length==0)return;short[] copy=pcm.clone();worker.execute(()->{if(!isModelReady())return;long t=SystemClock.elapsedRealtime();float[] f=new float[copy.length];for(int i=0;i<f.length;i++)f[i]=copy[i]/32768f;String result="";try{result=nativeTranscribeTurkish(f,4);}catch(Exception|LinkageError e){android.util.Log.e("YakutWhisper","Recognition",e);}if(!closed&&listener!=null)listener.onTranscript(result==null?"":result,SystemClock.elapsedRealtime()-t);});}
 public synchronized void release(){if(closed)return;closed=true;ready=false;worker.execute(()->{if(available)nativeFreeModel();});worker.shutdown();}
 private native boolean nativeInitModel(String path);
 private native String nativeTranscribeTurkish(float[] pcm,int threads);
 private native void nativeFreeModel();
}
