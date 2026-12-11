package tr.com.kumtas.yakut.ui;
import android.content.Context;
import android.view.Choreographer;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.view.Gravity;
import com.google.android.filament.*;
import com.google.android.filament.android.UiHelper;
import com.google.android.filament.utils.ModelViewer;
import com.google.android.filament.utils.Utils;
import com.google.android.filament.gltfio.Animator;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Locale;

public final class YakutCharacterView extends FrameLayout implements Choreographer.FrameCallback {
    private ModelViewer viewer;
    private boolean running = true, speaking = false, scheduled = false;
    private long start = 0;
    private int idle = -1, talk = -1;
    private final TextureView surface;
    public YakutCharacterView(Context context) {
        super(context);
        setBackgroundColor(0xffe8f3ff);
        surface = new TextureView(context);
        addView(surface, new LayoutParams(-1,-1));
        TextView label = new TextView(context);
        label.setText("YAKUT"); label.setTextColor(0xff0755a6);
        label.setGravity(Gravity.CENTER); label.setTextSize(12);
        LayoutParams lp = new LayoutParams(-1, 32, Gravity.BOTTOM);
        addView(label, lp);
        try {
            Utils.INSTANCE.init();
            viewer = new ModelViewer(surface, Engine.create(), new UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK), null);
            viewer.getScene().setSkybox(new Skybox.Builder().color(0.65f,0.78f,0.92f,1f).build(viewer.getEngine()));
            try (InputStream in = context.getAssets().open("character/yakut.glb"); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[65536]; int n;
                while ((n = in.read(buf)) != -1) out.write(buf,0,n);
                byte[] data = out.toByteArray();
                ByteBuffer direct = ByteBuffer.allocateDirect(data.length); direct.put(data); direct.flip();
                viewer.loadModelGlb(direct);
            }
            viewer.transformToUnitCube(new com.google.android.filament.utils.Float3(0f,0f,-4f));
            viewer.setCameraFocalLength(40f);
            Animator a = viewer.getAnimator();
            if (a != null) for(int i=0;i<a.getAnimationCount();i++) {
                String name=a.getAnimationName(i).toLowerCase(Locale.ROOT);
                if(idle<0 && (name.contains("idle")||name.contains("stand"))) idle=i;
                if(talk<0 && (name.contains("talk")||name.contains("speak")||name.contains("konus")||name.contains("gesture"))) talk=i;
            }
            if (a != null && idle<0 && a.getAnimationCount()>0) idle=0;
            if (talk<0) talk=idle;
        } catch(Throwable e) {
            android.util.Log.e("Yakut3D","Model load failed",e);
            label.setText("Yakut 3D yüklenemedi");
        }
    }
    public void setSpeaking(boolean value) { if(speaking!=value){speaking=value;start=0;} }
    public void setRunning(boolean value) { running=value; if(value) schedule(); else {Choreographer.getInstance().removeFrameCallback(this);scheduled=false;} }
    private void schedule(){if(running && isAttachedToWindow() && viewer!=null && !scheduled){scheduled=true;Choreographer.getInstance().postFrameCallback(this);}}
    @Override protected void onAttachedToWindow(){super.onAttachedToWindow();schedule();}
    @Override protected void onDetachedFromWindow(){setRunning(false);super.onDetachedFromWindow();}
    @Override public void doFrame(long nanos){
        scheduled=false;
        if(!running || viewer==null || !isAttachedToWindow())return;
        if(start==0)start=nanos;
        Animator a=viewer.getAnimator(); int idx=speaking?talk:idle;
        if(a!=null && idx>=0){float d=a.getAnimationDuration(idx);if(d>0)a.applyAnimation(idx,((nanos-start)/1e9f)%d);a.updateBoneMatrices();}
        viewer.render(nanos);schedule();
    }
}
