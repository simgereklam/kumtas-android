package tr.com.kumtas.yakut.audio;
public final class PcmRingBuffer {
 private final short[] data;
 private int head,size;
 public PcmRingBuffer(int capacity){if(capacity<=0)throw new IllegalArgumentException();data=new short[capacity];}
 public synchronized void write(short[] src,int offset,int count){if(offset<0||count<0||offset>src.length-count)throw new IndexOutOfBoundsException();for(int i=0;i<count;i++){data[head]=src[offset+i];head=(head+1)%data.length;if(size<data.length)size++;}}
 public synchronized int availableSamples(){return size;}
 public synchronized short[] readLatest(int requested){int n=Math.min(size,Math.max(0,requested));short[] out=new short[n];int start=(head-n+data.length)%data.length;for(int i=0;i<n;i++)out[i]=data[(start+i)%data.length];return out;}
 public synchronized void clear(){head=0;size=0;}
}
