package tr.com.kumtas.yakut.command;
import android.content.res.AssetManager;
import java.io.*;
import java.nio.*;
import org.tensorflow.lite.Interpreter;
public final class CommandRecognizer implements AutoCloseable {
 public enum Command { NONE,DUR,SUS,DEVAM_ET,YAKUT }
 private String loadError="";
 public String getLoadError(){return loadError;}
 private Interpreter model;
 private final float[][] mel=new float[64][257];
 private final double[] re=new double[512],im=new double[512],win=new double[400];
 private final float[][][][] input=new float[1][98][64][1];
 private final float[][] output=new float[1][5];
 private static double hz(double m){return 700*Math.expm1(m*Math.log(10)/2595);}
 public CommandRecognizer(AssetManager assets,String path){
 for(int i=0;i<400;i++)win[i]=.5-.5*Math.cos(2*Math.PI*i/399);
 double lo=2595*Math.log10(1+50./700),hi=2595*Math.log10(1+7600./700);
 for(int m=0;m<64;m++){double a=hz(lo+(hi-lo)*m/65),b=hz(lo+(hi-lo)*(m+1)/65),c=hz(lo+(hi-lo)*(m+2)/65);for(int k=0;k<257;k++){double f=k*16000./512;mel[m][k]=(float)(Math.max(0,Math.min((f-a)/(b-a),(c-f)/(c-b)))*2/(c-a));}}
 try(InputStream in=assets.open(path);ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);byte[] bytes=out.toByteArray();ByteBuffer buf=ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder());buf.put(bytes).rewind();model=new Interpreter(buf,new Interpreter.Options().setNumThreads(1));if(!java.util.Arrays.equals(model.getInputTensor(0).shape(),new int[]{1,98,64,1})||!java.util.Arrays.equals(model.getOutputTensor(0).shape(),new int[]{1,5})){loadError="Unexpected tensor shapes: "+java.util.Arrays.toString(model.getInputTensor(0).shape())+" / "+java.util.Arrays.toString(model.getOutputTensor(0).shape());model.close();model=null;}}catch(Exception|LinkageError e){loadError=e.toString();android.util.Log.e("YakutKWS","Model load",e);}
 }
 public boolean isReady(){return model!=null;}
 private void fft(){for(int i=1,j=0;i<512;i++){int bit=256;for(; (j&bit)!=0;bit>>=1)j^=bit;j^=bit;if(i<j){double t=re[i];re[i]=re[j];re[j]=t;}}for(int len=2;len<=512;len*=2){double angle=-2*Math.PI/len,cr=Math.cos(angle),ci=Math.sin(angle);for(int i=0;i<512;i+=len){double wr=1,wi=0;for(int j=0;j<len/2;j++){int u=i+j,v=u+len/2;double x=re[v]*wr-im[v]*wi,y=re[v]*wi+im[v]*wr;re[v]=re[u]-x;im[v]=im[u]-y;re[u]+=x;im[u]+=y;double w=wr*cr-wi*ci;wi=wr*ci+wi*cr;wr=w;}}}}
 public synchronized float[] predict(short[] pcm){if(model==null||pcm==null||pcm.length!=16000)return new float[]{1,0,0,0,0};float max=-Float.MAX_VALUE;for(int t=0;t<98;t++){java.util.Arrays.fill(re,0);java.util.Arrays.fill(im,0);for(int i=0;i<400;i++)re[i]=pcm[t*160+i]/32768.0*win[i];fft();for(int m=0;m<64;m++){double p=0;for(int k=0;k<257;k++)p+=(re[k]*re[k]+im[k]*im[k])*mel[m][k];float db=(float)(10*Math.log10(Math.max(p,1e-10)));input[0][t][m][0]=db;max=Math.max(max,db);}}for(int t=0;t<98;t++)for(int m=0;m<64;m++)input[0][t][m][0]=Math.max(-2,Math.min(2,(Math.max(-60,input[0][t][m][0]-max)+30)/15));model.run(input,output);return output[0].clone();}
 public synchronized void close(){if(model!=null){model.close();model=null;}}
}
