package tr.com.kumtas.yakut.vad;
import android.content.res.AssetManager;
import ai.onnxruntime.*;
import java.io.*;
import java.nio.LongBuffer;
import java.util.*;
public final class SileroVad implements AutoCloseable {
 private String loadError="";
 public String getLoadError(){return loadError;}
 private OrtEnvironment env;
 private OrtSession session;
 private float[][][] state=new float[2][1][128];
 private final float[] context=new float[64];
 public SileroVad(AssetManager assets,String path){try(InputStream in=assets.open(path);ByteArrayOutputStream out=new ByteArrayOutputStream();OrtSession.SessionOptions opts=new OrtSession.SessionOptions()){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);env=OrtEnvironment.getEnvironment();opts.setIntraOpNumThreads(1);session=env.createSession(out.toByteArray(),opts);}catch(Exception|LinkageError e){loadError=e.toString();android.util.Log.e("YakutVAD","Load",e);}}
 public boolean isReady(){return session!=null;}
 public synchronized void reset(){state=new float[2][1][128];Arrays.fill(context,0);}
 public synchronized float infer(short[] pcm){if(session==null||pcm.length!=512)return -1;float[][] x=new float[1][576];System.arraycopy(context,0,x[0],0,64);for(int i=0;i<512;i++)x[0][64+i]=pcm[i]/32768f;try(OnnxTensor input=OnnxTensor.createTensor(env,x);OnnxTensor st=OnnxTensor.createTensor(env,state);OnnxTensor sr=OnnxTensor.createTensor(env,LongBuffer.wrap(new long[]{16000}),new long[]{})){Map<String,OnnxTensor> m=new HashMap<>();m.put("input",input);m.put("state",st);m.put("sr",sr);try(OrtSession.Result result=session.run(m)){float[][] p=(float[][])result.get("output").get().getValue();state=(float[][][])result.get("stateN").get().getValue();System.arraycopy(x[0],512,context,0,64);return p[0][0];}}catch(Exception e){android.util.Log.e("YakutVAD","Inference",e);return -1;}}
 public synchronized void close(){if(session!=null){try{session.close();}catch(Exception ignored){}session=null;}}
}
