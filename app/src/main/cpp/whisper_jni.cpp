#include <jni.h>
#include <string>
#include <vector>
#include <mutex>
#include "whisper.h"
static std::mutex mu;
static whisper_context* ctx=nullptr;
extern "C" JNIEXPORT jboolean JNICALL Java_tr_com_kumtas_yakut_stt_WhisperRecognizer_nativeInitModel(JNIEnv* e,jobject,jstring path){
 std::lock_guard<std::mutex> lock(mu);
 if(!path)return JNI_FALSE;
 const char* p=e->GetStringUTFChars(path,nullptr);if(!p)return JNI_FALSE;
 if(ctx)whisper_free(ctx);
 auto cfg=whisper_context_default_params();cfg.use_gpu=false;
 ctx=whisper_init_from_file_with_params(p,cfg);e->ReleaseStringUTFChars(path,p);return ctx?JNI_TRUE:JNI_FALSE;
}
extern "C" JNIEXPORT jstring JNICALL Java_tr_com_kumtas_yakut_stt_WhisperRecognizer_nativeTranscribeTurkish(JNIEnv* e,jobject,jfloatArray pcm,jint threads){
 std::lock_guard<std::mutex> lock(mu);
 if(!ctx||!pcm)return e->NewStringUTF("");
 int n=e->GetArrayLength(pcm);if(n<=0)return e->NewStringUTF("");
 std::vector<float> samples(n);e->GetFloatArrayRegion(pcm,0,n,samples.data());
 auto p=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
 p.language="tr";p.translate=false;p.no_context=true;p.print_progress=false;p.print_realtime=false;p.print_timestamps=false;p.n_threads=threads>0?threads:4;
 if(whisper_full(ctx,p,samples.data(),n)!=0)return e->NewStringUTF("");
 std::string s;for(int i=0;i<whisper_full_n_segments(ctx);++i){const char* t=whisper_full_get_segment_text(ctx,i);if(t)s+=t;}
 auto first=s.find_first_not_of(" \t\r\n");if(first==std::string::npos)return e->NewStringUTF("");s=s.substr(first,s.find_last_not_of(" \t\r\n")-first+1);return e->NewStringUTF(s.c_str());
}
extern "C" JNIEXPORT void JNICALL Java_tr_com_kumtas_yakut_stt_WhisperRecognizer_nativeFreeModel(JNIEnv*,jobject){std::lock_guard<std::mutex> lock(mu);if(ctx){whisper_free(ctx);ctx=nullptr;}}
