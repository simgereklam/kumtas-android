package tr.com.kumtas.yakut;
import java.util.*;
import android.content.SharedPreferences;
final class CommandEngine {
 final SharedPreferences prefs;
 final Map<String,List<float[][]>> templates=new HashMap<>();
 final ArrayList<float[]> frames=new ArrayList<>();
 volatile String training=null;
 int quiet=0; boolean started=false;
 CommandEngine(SharedPreferences p){prefs=p;for(String k:new String[]{"dur","sus","devam et","yakut"}){List<float[][]> l=new ArrayList<>();templates.put(k,l);for(int i=0;i<3;i++){String s=p.getString(k+i,"");if(s.isEmpty())continue;try{String[] rows=s.split(";");float[][] x=new float[rows.length][12];for(int j=0;j<rows.length;j++){String[] v=rows[j].split(",");for(int b=0;b<12;b++)x[j][b]=Float.parseFloat(v[b]);}l.add(x);}catch(Exception ignored){}}}}
 synchronized void train(String k){training=k;frames.clear();started=false;quiet=0;}
 synchronized String feed(short[] pcm,int n){
 if(n<160)return null; double e=0;for(int i=0;i<n;i++)e+=(double)pcm[i]*pcm[i];double rms=Math.sqrt(e/n);
 if(rms>220){started=true;quiet=0;}else if(started)quiet++;
 if(!started)return null;
 if(quiet<2)frames.add(feature(pcm,n));
 if(quiet<6&&frames.size()<100)return null;
 float[][] x=frames.toArray(new float[0][]);frames.clear();started=false;quiet=0;
 if(x.length<7||x.length>90)return null;
 if(training!=null){String k=training;training=null;List<float[][]> l=templates.get(k);if(l.size()==3)l.remove(0);l.add(x);SharedPreferences.Editor ed=prefs.edit();for(int i=0;i<l.size();i++){StringBuilder s=new StringBuilder();for(float[] row:l.get(i)){for(float v:row)s.append(v).append(',');s.append(';');}ed.putString(k+i,s.toString());}ed.apply();return "trained:"+k+":"+l.size();}
 String best=null;double d=1e9,second=1e9;for(String k:templates.keySet()){double kd=1e9;for(float[][] t:templates.get(k))kd=Math.min(kd,distance(x,t));if(kd<d){second=d;d=kd;best=k;}else second=Math.min(second,kd);}
 return d<0.32&&d<second*0.78?best:null;
 }
 static float[] feature(short[] p,int n){float[] f=new float[12];double mean=0;for(int b=0;b<12;b++){double w=2*Math.PI*(250*Math.pow(1.29,b))/16000;double c=2*Math.cos(w),a=0,z=0;for(int i=0;i<n;i++){double v=p[i]*(0.5-0.5*Math.cos(2*Math.PI*i/(n-1)))+c*a-z;z=a;a=v;}f[b]=(float)Math.log(1+Math.max(0,a*a+z*z-c*a*z));mean+=f[b];}double norm=0;for(int b=0;b<12;b++){f[b]-=mean/12;norm+=f[b]*f[b];}for(int b=0;b<12;b++)f[b]/=Math.sqrt(norm+1e-6);return f;}
 static double distance(float[][] a,float[][] b){if(a.length>2*b.length||b.length>2*a.length)return 1e9;double[] prev=new double[b.length+1];Arrays.fill(prev,1e9);prev[0]=0;for(float[] x:a){double[] cur=new double[b.length+1];Arrays.fill(cur,1e9);for(int j=1;j<cur.length;j++){double d=0;for(int k=0;k<12;k++){double v=x[k]-b[j-1][k];d+=v*v;}cur[j]=d+Math.min(prev[j-1],Math.min(prev[j],cur[j-1]));}prev=cur;}return prev[b.length]/Math.max(a.length,b.length);}
}