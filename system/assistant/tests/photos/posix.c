/* Host-only JNI adapter for public android.system.Os calls. No mocked path resolution. */
#include <jni.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <stdio.h>
#include <string.h>
#include <errno.h>
#include <stdlib.h>
static jfieldID field(JNIEnv *e, jobject fd) { return (*e)->GetFieldID(e, (*e)->GetObjectClass(e, fd), "fd", "I"); }
static int number(JNIEnv *e, jobject fd) { return (*e)->GetIntField(e, fd, field(e, fd)); }
static void fail(JNIEnv *e) { (*e)->ThrowNew(e, (*e)->FindClass(e, "android/system/ErrnoException"), strerror(errno)); }
static jobject descriptor(JNIEnv *e, int fd) {
    if (fd < 0) { fail(e); return NULL; }
    jclass c=(*e)->FindClass(e,"java/io/FileDescriptor");
    jobject out=(*e)->NewObject(e,c,(*e)->GetMethodID(e,c,"<init>","()V"));
    (*e)->SetIntField(e,out,field(e,out),fd); return out;
}
JNIEXPORT jobject JNICALL Java_android_system_Os_openNative(JNIEnv *e,jclass c,jstring path,jint flags) {
    const char *p=(*e)->GetStringUTFChars(e,path,NULL);
    int f=O_RDONLY | ((flags&1)?O_NOFOLLOW:0) | ((flags&2)?O_CLOEXEC:0) | ((flags&4)?O_NONBLOCK:0);
    int fd;
    if (!strncmp(p,"/proc/self/fd/",14)) {
        char *end; int parent=(int)strtol(p+14,&end,10);
        fd=(*end=='/')?openat(parent,end+1,f):-1;
    } else fd=open(p,f);
    (*e)->ReleaseStringUTFChars(e,path,p); return descriptor(e,fd);
}
JNIEXPORT jobject JNICALL Java_android_system_Os_dup(JNIEnv *e,jclass c,jobject fd) { return descriptor(e,dup(number(e,fd))); }
JNIEXPORT void JNICALL Java_android_system_Os_close(JNIEnv *e,jclass c,jobject fd) {
    int n=number(e,fd); (*e)->SetIntField(e,fd,field(e,fd),-1); if(close(n))fail(e);
}
JNIEXPORT jlong JNICALL Java_android_system_Os_lseek(JNIEnv *e,jclass c,jobject fd,jlong offset,jint whence) {
    off_t n=lseek(number(e,fd),offset,whence); if(n<0)fail(e); return n;
}
JNIEXPORT jint JNICALL Java_android_system_Os_number(JNIEnv *e,jclass c,jobject fd) { return number(e,fd); }
JNIEXPORT jlongArray JNICALL Java_android_system_Os_stat(JNIEnv *e,jclass c,jobject fd) {
    struct stat s; if(fstat(number(e,fd),&s)) { fail(e); return NULL; }
    jlong values[2]={s.st_mode,s.st_size}; jlongArray out=(*e)->NewLongArray(e,2);
    (*e)->SetLongArrayRegion(e,out,0,2,values); return out;
}

/* Translate a pinned descriptor for NIO album checks on hosts without /proc (macOS). */
JNIEXPORT jstring JNICALL Java_android_system_Os_descriptorPath(JNIEnv *e,jclass c,jint fd) {
    char path[4096];
#ifdef __APPLE__
    if(fcntl(fd,F_GETPATH,path)<0) { fail(e); return NULL; }
#else
    char link[64]; snprintf(link,sizeof(link),"/proc/self/fd/%d",fd);
    ssize_t count=readlink(link,path,sizeof(path)-1);
    if(count<0) { fail(e); return NULL; }
    path[count]=0;
#endif
    return (*e)->NewStringUTF(e,path);
}
