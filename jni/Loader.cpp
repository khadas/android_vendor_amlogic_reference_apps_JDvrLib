#include <assert.h>
#include <unistd.h>
#include <vector>
#include <algorithm>

using namespace std;

#include "log.h"
#include "Loader.h"
#include "JDvrLibJNI.h"
#include "Utilities.h"

struct jdvr_file_t {
    jmethodID constructor1MID;
    jmethodID constructor2MID;
    jmethodID constructor3MID;
    jmethodID isTimeshiftMID;
    jmethodID durationMID;
    jmethodID duration2MID;
    jmethodID sizeMID;
    jmethodID size2MID;
    jmethodID getPlayingTimeMID;
    jmethodID getStartTimeMID;
    jmethodID getSegmentIdBeingReadMID;
    jmethodID getFirstSegmentIdMID;
    jmethodID getLastSegmentIdMID;
    jmethodID getNumberOfSegmentsMID;
    jmethodID getVideoPIDMID;
    jmethodID getVideoFormatMID;
    jmethodID getVideoMIMETypeMID;
    jmethodID getAudioPIDMID;
    jmethodID getAudioFormatMID;
    jmethodID getAudioMIMETypeMID;
    jmethodID isEncryptedMID;
    jmethodID closeMID;
    jmethodID removeMID;
};

struct jdvr_recorder_t {
    jmethodID constructorMID;
    jmethodID addStreamMID;
    jmethodID removeStreamMID;
    jmethodID startMID;
    jmethodID pauseMID;
    jmethodID stopMID;
    jmethodID sendMessageMID;
};

struct jdvr_player_t {
    jmethodID constructorMID;
    jmethodID playMID;
    jmethodID pauseMID;
    jmethodID stopMID;
    jmethodID seekMID;
    jmethodID setSpeedMID;
    jmethodID sendMessageMID;
};

struct message_t {
    jmethodID constructorMID;
    jfieldID whatField;
    jfieldID arg1Field;
    jfieldID arg2Field;
    jfieldID objField;
};

struct recording_progress_t {
    jfieldID sessionNumberField;
    jfieldID stateField;
    jfieldID durationField;
    jfieldID startTimeField;
    jfieldID endTimeField;
    jfieldID numberOfSegmentsField;
    jfieldID firstSegmentIdField;
    jfieldID lastSegmentIdField;
    jfieldID sizeField;
};

struct playback_progress_t {
    jfieldID sessionNumberField;
    jfieldID stateField;
    jfieldID speedField;
    jfieldID currTimeField;
    jfieldID startTimeField;
    jfieldID endTimeField;
    jfieldID durationField;
    jfieldID currSegmentIdField;
    jfieldID firstSegmentIdField;
    jfieldID lastSegmentIdField;
    jfieldID numberOfSegmentsField;
};

struct jdvr_recorder_settings_t {
    jmethodID constructorMID;
    jfieldID recorderBufferSizeField;
    jfieldID filterBufferSizeField;
    jfieldID segmentSizeField;
    jfieldID dvrEncryptingField;
    jfieldID dvrEncModeField;
    jfieldID dvrBlockSizeField;
};

static jclass gJDvrFileCls;
static jdvr_file_t gJDvrFileCtx;

static jclass gJDvrRecorderCls;
static jdvr_recorder_t gJDvrRecorderCtx;

static jclass gJDvrPlayerCls;
static jdvr_player_t gJDvrPlayerCtx;

static jclass gMessageCls;
static message_t gMessageCtx;

static jclass gRecordingProgressCls;
static recording_progress_t gRecordingProgressCtx;

static jclass gPlaybackProgressCls;
static playback_progress_t gPlaybackProgressCtx;

static jclass gJDvrRecorderSettingsCls;
static jdvr_recorder_settings_t gJDvrRecorderSettingsCtx;

static volatile bool gJniInit = false;
JavaVM* Loader::mJavaVM = nullptr;

vector<am_dvr_file_handle> vecDvrFiles;  // an array of JDvrFile*
vector<am_dvr_recorder_handle> vecDvrRecorders;  // an array of JDvrRecorder*
vector<am_dvr_player_handle> vecDvrPlayers;  // an array of JDvrPlayer*

static jint native_notifyJDvrRecorderEvent(JNIEnv *env, jobject jListener, jobject jRecorder, jobject jMessage);
static jint native_notifyJDvrPlayerEvent(JNIEnv *env, jobject jListener, jobject jPlayer, jobject jMessage);

static const JNINativeMethod gJniJDvrRecorderListenerMethods[] = {
            { "native_notifyJDvrRecorderEvent", "(Lcom/droidlogic/jdvrlib/JDvrRecorder;Landroid/os/Message;)V", (void*)native_notifyJDvrRecorderEvent},
};

static const JNINativeMethod gJniJDvrPlayerListenerMethods[] = {
            { "native_notifyJDvrPlayerEvent", "(Lcom/droidlogic/jdvrlib/JDvrPlayer;Landroid/os/Message;)V", (void*)native_notifyJDvrPlayerEvent},
};

jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    jint result = -1;
    JNIEnv* env = NULL;

    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    Loader::setJavaVM(vm);
    if (vm->GetEnv((void**)&env, JNI_VERSION_1_4) != JNI_OK) {
        ALOGE("ERROR: GetEnv failed");
        return -1;
    }
    ALOGD("%s, env:%p",__func__,env);

    AmDvr_registerJNI(env);

    return JNI_VERSION_1_4;
}

// Loader
void Loader::setJavaVM(JavaVM* javaVM) {
    mJavaVM = javaVM;
    ALOGD("%s %p",__func__,mJavaVM);
}

/** return a pointer to the JNIEnv for this thread */
JNIEnv* Loader::getJNIEnv() {
    if (mJavaVM == nullptr)
    {
        ALOGE("%s, java vm is null",__func__);
        return nullptr;
    }
    JNIEnv* env;
    int ret = mJavaVM->GetEnv((void**) &env, JNI_VERSION_1_4);
    if (ret != JNI_OK) {
        ALOGE("%s, fail to get JNIEnv*, ret:%d",__func__,ret);
        return nullptr;
    }
    return env;
}

/** create a JNIEnv* for this thread or assert if one already exists */
JNIEnv* Loader::attachJNIEnv(const char *envName) {
    assert(getJNIEnv() == nullptr);
    JNIEnv* env = nullptr;
    JavaVMAttachArgs args = { JNI_VERSION_1_4, envName, NULL };
    int result = mJavaVM->AttachCurrentThread(&env, (void*) &args);
    if (result != JNI_OK) {
        ALOGE("%d thread attach failed: %#x", gettid(), result);
    }
    return env;
}

/** detach the current thread from the JavaVM */
void Loader::detachJNIEnv() {
    ALOGV("%d detachJNIEnv", gettid());
    mJavaVM->DetachCurrentThread();
}

bool Loader::initJDvrLibJNI(JNIEnv *jniEnv) {
    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    JNIEnv *env = jniEnv;
    if (env == nullptr) {
        env = Loader::getJNIEnv();
        if (env == nullptr) {
            ALOGE("Failed to get JNIEnv*, attaching thread failed");
            return false;
        }
    }

    // JDvrFile
    jclass jdvrfileCls = env->FindClass("com/droidlogic/jdvrlib/JDvrFile");
    gJDvrFileCls = static_cast<jclass>(env->NewGlobalRef(jdvrfileCls));
    env->DeleteLocalRef(jdvrfileCls);
    gJDvrFileCtx.constructor1MID = GetMethodIDOrDie(env, gJDvrFileCls, "<init>", "(Ljava/lang/String;Z)V");
    gJDvrFileCtx.constructor2MID = GetMethodIDOrDie(env, gJDvrFileCls, "<init>", "(Ljava/lang/String;JIZ)V");
    gJDvrFileCtx.constructor3MID = GetMethodIDOrDie(env, gJDvrFileCls, "<init>", "(Ljava/lang/String;)V");
    gJDvrFileCtx.isTimeshiftMID = GetMethodIDOrDie(env, gJDvrFileCls, "isTimeshift", "()Z");
    gJDvrFileCtx.durationMID = GetMethodIDOrDie(env, gJDvrFileCls, "duration", "()J");
    gJDvrFileCtx.duration2MID = GetStaticMethodIDOrDie(env, gJDvrFileCls, "duration2", "(Ljava/lang/String;)J");
    gJDvrFileCtx.sizeMID = GetMethodIDOrDie(env, gJDvrFileCls, "size", "()J");
    gJDvrFileCtx.size2MID = GetStaticMethodIDOrDie(env, gJDvrFileCls, "size2", "(Ljava/lang/String;)J");
    gJDvrFileCtx.getPlayingTimeMID = GetMethodIDOrDie(env, gJDvrFileCls, "getPlayingTime", "()J");
    gJDvrFileCtx.getStartTimeMID = GetMethodIDOrDie(env, gJDvrFileCls, "getStartTime", "()J");
    gJDvrFileCtx.getSegmentIdBeingReadMID = GetMethodIDOrDie(env, gJDvrFileCls, "getSegmentIdBeingRead", "()I");
    gJDvrFileCtx.getFirstSegmentIdMID = GetMethodIDOrDie(env, gJDvrFileCls, "getFirstSegmentId", "()I");
    gJDvrFileCtx.getLastSegmentIdMID = GetMethodIDOrDie(env, gJDvrFileCls, "getLastSegmentId", "()I");
    gJDvrFileCtx.getNumberOfSegmentsMID = GetMethodIDOrDie(env, gJDvrFileCls, "getNumberOfSegments", "()I");
    gJDvrFileCtx.getVideoPIDMID = GetMethodIDOrDie(env, gJDvrFileCls, "getVideoPID", "()I");
    gJDvrFileCtx.getVideoFormatMID = GetMethodIDOrDie(env, gJDvrFileCls, "getVideoFormat", "()I");
    gJDvrFileCtx.getVideoMIMETypeMID = GetMethodIDOrDie(env, gJDvrFileCls, "getVideoMIMEType", "()Ljava/lang/String;");
    gJDvrFileCtx.getAudioPIDMID = GetMethodIDOrDie(env, gJDvrFileCls, "getAudioPID", "()I");
    gJDvrFileCtx.getAudioFormatMID = GetMethodIDOrDie(env, gJDvrFileCls, "getAudioFormat", "()I");
    gJDvrFileCtx.getAudioMIMETypeMID = GetMethodIDOrDie(env, gJDvrFileCls, "getAudioMIMEType", "()Ljava/lang/String;");
    gJDvrFileCtx.isEncryptedMID = GetMethodIDOrDie(env, gJDvrFileCls, "isEncrypted", "()Z");
    gJDvrFileCtx.closeMID = GetMethodIDOrDie(env, gJDvrFileCls, "close", "()V");
    gJDvrFileCtx.removeMID = GetStaticMethodIDOrDie(env, gJDvrFileCls, "delete2", "(Ljava/lang/String;)Z");

    // JDvrRecorder
    jclass jdvrrecorderCls = env->FindClass("com/droidlogic/jdvrlib/JDvrRecorder");
    gJDvrRecorderCls = static_cast<jclass>(env->NewGlobalRef(jdvrrecorderCls));
    env->DeleteLocalRef(jdvrrecorderCls);
    gJDvrRecorderCtx.constructorMID = GetMethodIDOrDie(env, gJDvrRecorderCls, "<init>",
            "("
            "Landroid/media/tv/tuner/Tuner;"
            "Lcom/droidlogic/jdvrlib/JDvrFile;"
            "Lcom/droidlogic/jdvrlib/JDvrRecorderSettings;"
            "Ljava/util/concurrent/Executor;"
            "Lcom/droidlogic/jdvrlib/OnJDvrRecorderEventListener;"
            ")V");
    gJDvrRecorderCtx.addStreamMID = GetMethodIDOrDie(env, gJDvrRecorderCls, "addStream", "(III)Z");
    gJDvrRecorderCtx.removeStreamMID = GetMethodIDOrDie(env, gJDvrRecorderCls, "removeStream", "(I)Z");
    gJDvrRecorderCtx.startMID = GetMethodIDOrDie(env, gJDvrRecorderCls, "start", "()Z");
    gJDvrRecorderCtx.pauseMID = GetMethodIDOrDie(env, gJDvrRecorderCls, "pause", "()Z");
    gJDvrRecorderCtx.stopMID = GetMethodIDOrDie(env, gJDvrRecorderCls, "stop", "()Z");
    gJDvrRecorderCtx.sendMessageMID = GetMethodIDOrDie(env, gJDvrRecorderCls, "sendMessage", "(Landroid/os/Message;)Z");

    // JDvrPlayer
    jclass jdvrplayerCls = env->FindClass("com/droidlogic/jdvrlib/JDvrPlayer");
    gJDvrPlayerCls = static_cast<jclass>(env->NewGlobalRef(jdvrplayerCls));
    env->DeleteLocalRef(jdvrplayerCls);
    gJDvrPlayerCtx.constructorMID = GetMethodIDOrDie(env, gJDvrPlayerCls, "<init>",
            "("
            "Lcom/amlogic/asplayer/api/ASPlayer;"
            "Lcom/droidlogic/jdvrlib/JDvrFile;"
            "Lcom/droidlogic/jdvrlib/JDvrPlayerSettings;"
            "Ljava/util/concurrent/Executor;"
            "Lcom/droidlogic/jdvrlib/OnJDvrPlayerEventListener;"
            ")V");
    gJDvrPlayerCtx.playMID = GetMethodIDOrDie(env, gJDvrPlayerCls, "play", "()Z");
    gJDvrPlayerCtx.pauseMID = GetMethodIDOrDie(env, gJDvrPlayerCls, "pause", "()Z");
    gJDvrPlayerCtx.stopMID = GetMethodIDOrDie(env, gJDvrPlayerCls, "stop", "()Z");
    gJDvrPlayerCtx.seekMID = GetMethodIDOrDie(env, gJDvrPlayerCls, "seek", "(I)Z");
    gJDvrPlayerCtx.setSpeedMID = GetMethodIDOrDie(env, gJDvrPlayerCls, "setSpeed", "(D)Z");
    gJDvrPlayerCtx.sendMessageMID = GetMethodIDOrDie(env, gJDvrPlayerCls, "sendMessage", "(Landroid/os/Message;)Z");

    // Message
    jclass messageCls = env->FindClass("android/os/Message");
    gMessageCls = static_cast<jclass>(env->NewGlobalRef(messageCls));
    env->DeleteLocalRef(messageCls);
    gMessageCtx.constructorMID = GetMethodIDOrDie(env, gMessageCls, "<init>", "()V");
    gMessageCtx.whatField = GetFieldIDOrDie(env, gMessageCls, "what", "I");
    gMessageCtx.arg1Field = GetFieldIDOrDie(env, gMessageCls, "arg1", "I");
    gMessageCtx.arg2Field = GetFieldIDOrDie(env, gMessageCls, "arg2", "I");
    gMessageCtx.objField = GetFieldIDOrDie(env, gMessageCls, "obj", "Ljava/lang/Object;");

    // JDvrRecordingProgress
    jclass recordingprogressCls = env->FindClass("com/droidlogic/jdvrlib/JDvrRecorder$JDvrRecordingProgress");
    gRecordingProgressCls = static_cast<jclass>(env->NewGlobalRef(recordingprogressCls));
    env->DeleteLocalRef(recordingprogressCls);
    gRecordingProgressCtx.sessionNumberField = GetFieldIDOrDie(env, gRecordingProgressCls, "sessionNumber", "I");
    gRecordingProgressCtx.stateField = GetFieldIDOrDie(env, gRecordingProgressCls, "state", "I");
    gRecordingProgressCtx.durationField = GetFieldIDOrDie(env, gRecordingProgressCls, "duration", "J");
    gRecordingProgressCtx.startTimeField = GetFieldIDOrDie(env, gRecordingProgressCls, "startTime", "J");
    gRecordingProgressCtx.endTimeField = GetFieldIDOrDie(env, gRecordingProgressCls, "endTime", "J");
    gRecordingProgressCtx.numberOfSegmentsField = GetFieldIDOrDie(env, gRecordingProgressCls, "numberOfSegments", "I");
    gRecordingProgressCtx.firstSegmentIdField = GetFieldIDOrDie(env, gRecordingProgressCls, "firstSegmentId", "I");
    gRecordingProgressCtx.lastSegmentIdField = GetFieldIDOrDie(env, gRecordingProgressCls, "lastSegmentId", "I");
    gRecordingProgressCtx.sizeField = GetFieldIDOrDie(env, gRecordingProgressCls, "size", "J");

    // JDvrPlaybackProgress
    jclass playbackprogressCls = env->FindClass("com/droidlogic/jdvrlib/JDvrPlayer$JDvrPlaybackProgress");
    gPlaybackProgressCls = static_cast<jclass>(env->NewGlobalRef(playbackprogressCls));
    env->DeleteLocalRef(playbackprogressCls);
    gPlaybackProgressCtx.sessionNumberField = GetFieldIDOrDie(env, gPlaybackProgressCls, "sessionNumber", "I");
    gPlaybackProgressCtx.stateField = GetFieldIDOrDie(env, gPlaybackProgressCls, "state", "I");
    gPlaybackProgressCtx.speedField = GetFieldIDOrDie(env, gPlaybackProgressCls, "speed", "D");
    gPlaybackProgressCtx.currTimeField = GetFieldIDOrDie(env, gPlaybackProgressCls, "currTime", "J");
    gPlaybackProgressCtx.startTimeField = GetFieldIDOrDie(env, gPlaybackProgressCls, "startTime", "J");
    gPlaybackProgressCtx.endTimeField = GetFieldIDOrDie(env, gPlaybackProgressCls, "endTime", "J");
    gPlaybackProgressCtx.durationField = GetFieldIDOrDie(env, gPlaybackProgressCls, "duration", "J");
    gPlaybackProgressCtx.currSegmentIdField = GetFieldIDOrDie(env, gPlaybackProgressCls, "currSegmentId", "I");
    gPlaybackProgressCtx.firstSegmentIdField = GetFieldIDOrDie(env, gPlaybackProgressCls, "firstSegmentId", "I");
    gPlaybackProgressCtx.lastSegmentIdField = GetFieldIDOrDie(env, gPlaybackProgressCls, "lastSegmentId", "I");
    gPlaybackProgressCtx.numberOfSegmentsField = GetFieldIDOrDie(env, gPlaybackProgressCls, "numberOfSegments", "I");

    // JDvrRecorderSettings
    jclass recordersettingsCls = env->FindClass("com/droidlogic/jdvrlib/JDvrRecorderSettings");
    gJDvrRecorderSettingsCls = static_cast<jclass>(env->NewGlobalRef(recordersettingsCls));
    env->DeleteLocalRef(recordersettingsCls);
    gJDvrRecorderSettingsCtx.constructorMID = GetMethodIDOrDie(env, gJDvrRecorderSettingsCls, "<init>", "()V");
    gJDvrRecorderSettingsCtx.recorderBufferSizeField = GetFieldIDOrDie(env, gJDvrRecorderSettingsCls, "recorderBufferSize", "I");
    gJDvrRecorderSettingsCtx.filterBufferSizeField = GetFieldIDOrDie(env, gJDvrRecorderSettingsCls, "filterBufferSize", "I");
    gJDvrRecorderSettingsCtx.segmentSizeField = GetFieldIDOrDie(env, gJDvrRecorderSettingsCls, "segmentSize", "I");
    gJDvrRecorderSettingsCtx.dvrEncryptingField = GetFieldIDOrDie(env, gJDvrRecorderSettingsCls, "dvrEncrypting", "Z");
    gJDvrRecorderSettingsCtx.dvrEncModeField = GetFieldIDOrDie(env, gJDvrRecorderSettingsCls, "dvrEncMode", "I");
    gJDvrRecorderSettingsCtx.dvrBlockSizeField = GetFieldIDOrDie(env, gJDvrRecorderSettingsCls, "dvrBlockSize", "I");

    registerNativeMethods(env,
            "com/droidlogic/jdvrlib/JNIJDvrRecorderListener",
            gJniJDvrRecorderListenerMethods, 1);

    registerNativeMethods(env,
            "com/droidlogic/jdvrlib/JNIJDvrPlayerListener",
            gJniJDvrPlayerListenerMethods, 1);

    gJniInit = true;
    return true;
}

JNIEnv* Loader::getOrAttachJNIEnv(bool *attach) {
    assert(mJavaVM != nullptr);
    *attach = false;
    JNIEnv* env = nullptr;
    mJavaVM->GetEnv((void**) &env, JNI_VERSION_1_4);
    if (env == nullptr) {
        JavaVMAttachArgs args = { JNI_VERSION_1_4, NULL, NULL };
        int result = mJavaVM->AttachCurrentThread(&env, (void*) &args);
        if (result != JNI_OK) {
            ALOGE("%d thread attach failed: %#x", gettid(), result);
            return nullptr;
        }
        *attach = true;
    }
    return env;
}

void Loader::detachJNIEnv(bool detach) {
    assert(mJavaVM != nullptr);
    if (detach) {
        ALOGV("%d detachJNIEnv", gettid());
        mJavaVM->DetachCurrentThread();
    }
}

// JDvrFile
JDvrFile::JDvrFile(jstring path_prefix, jboolean trunc)
    : mJavaJDvrFile(NULL)
{
    ALOGD("%s",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return;
    }
    const char* str = env->GetStringUTFChars(path_prefix,0);
    if (str != NULL) {
        ALOGD("%s path_prefix:%s",__PRETTY_FUNCTION__,str);
        env->ReleaseStringUTFChars(path_prefix,str);
    }
    jobject file = env->NewObject(gJDvrFileCls, gJDvrFileCtx.constructor1MID,
            path_prefix, trunc);
    if (file != NULL) {
        mJavaJDvrFile = MakeGlobalRefOrDie(env, file);
        env->DeleteLocalRef(file);
    }
    Loader::detachJNIEnv(attachedJni);
}

JDvrFile::JDvrFile(jstring path_prefix, jlong limit_size, jint limit_seconds,jboolean trunc)
    : mJavaJDvrFile(NULL)
{
    ALOGD("%s",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return;
    }
    const char* str = env->GetStringUTFChars(path_prefix,0);
    if (str != NULL) {
        ALOGD("%s path_prefix:%s",__PRETTY_FUNCTION__,str);
        env->ReleaseStringUTFChars(path_prefix,str);
    }
    jobject file = env->NewObject(gJDvrFileCls, gJDvrFileCtx.constructor2MID,
            path_prefix, limit_size, limit_seconds, trunc);
    if (file != NULL) {
        mJavaJDvrFile = MakeGlobalRefOrDie(env, file);
        env->DeleteLocalRef(file);
    }
    Loader::detachJNIEnv(attachedJni);
}

JDvrFile::JDvrFile(jstring path_prefix)
    : mJavaJDvrFile(NULL)
{
    ALOGD("%s",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return;
    }
    const char* str = env->GetStringUTFChars(path_prefix,0);
    if (str != NULL) {
        ALOGD("%s path_prefix:%s",__PRETTY_FUNCTION__,str);
        env->ReleaseStringUTFChars(path_prefix,str);
    }
    jobject file = env->NewObject(gJDvrFileCls, gJDvrFileCtx.constructor3MID, path_prefix);
    if (file != NULL) {
        mJavaJDvrFile = MakeGlobalRefOrDie(env, file);
        env->DeleteLocalRef(file);
    }
    Loader::detachJNIEnv(attachedJni);
}

JDvrFile::~JDvrFile() {
    ALOGD("%s mJavaJDvrFile:%p",__PRETTY_FUNCTION__,mJavaJDvrFile);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (mJavaJDvrFile != NULL) {
        env->DeleteGlobalRef(mJavaJDvrFile);
        mJavaJDvrFile = NULL;
    }
    Loader::detachJNIEnv(attachedJni);
}

bool JDvrFile::isTimeshift() {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrFile, gJDvrFileCtx.isTimeshiftMID);
    //ALOGD("%s, returns %d",__func__,(int)result);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

long JDvrFile::duration()
{
    if (mJavaJDvrFile == NULL) {
        return 0L;
    }
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jlong result = env->CallLongMethod(mJavaJDvrFile, gJDvrFileCtx.durationMID);
    //ALOGD("%s, returns %d",__func__,(long)result);
    Loader::detachJNIEnv(attachedJni);
    return (long)result;
}

long JDvrFile::duration2(jstring path_prefix)
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return false;
    }
    jlong result = env->CallStaticLongMethod(gJDvrFileCls,gJDvrFileCtx.duration2MID,path_prefix);
    Loader::detachJNIEnv(attachedJni);
    return (long)result;
}

int64_t JDvrFile::size()
{
    if (mJavaJDvrFile == NULL) {
        return 0L;
    }
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jlong result = env->CallLongMethod(mJavaJDvrFile, gJDvrFileCtx.sizeMID);
    //ALOGD("%s, returns %lld",__func__,result);
    Loader::detachJNIEnv(attachedJni);
    return (int64_t)result;
}

int64_t JDvrFile::size2(jstring path_prefix)
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return false;
    }
    jlong result = env->CallStaticLongMethod(gJDvrFileCls,gJDvrFileCtx.size2MID,path_prefix);
    Loader::detachJNIEnv(attachedJni);
    return (int64_t)result;
}

long JDvrFile::getPlayingTime()
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jlong result = env->CallLongMethod(mJavaJDvrFile, gJDvrFileCtx.getPlayingTimeMID);
    //ALOGD("%s, returns %d",__func__,(long)result);
    Loader::detachJNIEnv(attachedJni);
    return (long)result;
}

long JDvrFile::getStartTime()
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jlong result = env->CallLongMethod(mJavaJDvrFile, gJDvrFileCtx.getStartTimeMID);
    //ALOGD("%s, returns %d",__func__,(long)result);
    Loader::detachJNIEnv(attachedJni);
    return (long)result;
}

int JDvrFile::getSegmentIdBeingRead()
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jint result = env->CallIntMethod(mJavaJDvrFile, gJDvrFileCtx.getSegmentIdBeingReadMID);
    //ALOGD("%s, returns %d",__func__,(long)result);
    Loader::detachJNIEnv(attachedJni);
    return (int)result;
}

int JDvrFile::getFirstSegmentId()
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jint result = env->CallIntMethod(mJavaJDvrFile, gJDvrFileCtx.getFirstSegmentIdMID);
    //ALOGD("%s, returns %d",__func__,(long)result);
    Loader::detachJNIEnv(attachedJni);
    return (int)result;
}

int JDvrFile::getLastSegmentId()
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jint result = env->CallIntMethod(mJavaJDvrFile, gJDvrFileCtx.getLastSegmentIdMID);
    //ALOGD("%s, returns %d",__func__,(long)result);
    Loader::detachJNIEnv(attachedJni);
    return (int)result;
}

int JDvrFile::getNumberOfSegments()
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jint result = env->CallIntMethod(mJavaJDvrFile, gJDvrFileCtx.getNumberOfSegmentsMID);
    //ALOGD("%s, returns %d",__func__,(long)result);
    Loader::detachJNIEnv(attachedJni);
    return (int)result;
}

int JDvrFile::getVideoPID() {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jint result = env->CallIntMethod(mJavaJDvrFile, gJDvrFileCtx.getVideoPIDMID);
    //ALOGD("%s, returns %d",__func__,(int)result);
    Loader::detachJNIEnv(attachedJni);
    return (int)result;
}

int JDvrFile::getVideoFormat() {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jint result = env->CallIntMethod(mJavaJDvrFile, gJDvrFileCtx.getVideoFormatMID);
    //ALOGD("%s, returns %d",__func__,(int)result);
    Loader::detachJNIEnv(attachedJni);
    return (int)result;
}

int JDvrFile::getVideoMIMEType(char* buf, int buf_len) {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jstring result = (jstring)env->CallObjectMethod(mJavaJDvrFile, gJDvrFileCtx.getVideoMIMETypeMID);
    const char* str = env->GetStringUTFChars(result,0);
    //ALOGD("%s, returns %s",__func__,str);
    strncpy(buf,str,buf_len);
    env->ReleaseStringUTFChars(result,str);
    env->DeleteLocalRef(result);
    Loader::detachJNIEnv(attachedJni);
    return (buf_len>0) ? JNI_OK : JNI_ERR;
}

int JDvrFile::getAudioPID() {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jint result = env->CallIntMethod(mJavaJDvrFile, gJDvrFileCtx.getAudioPIDMID);
    //ALOGD("%s, returns %d",__func__,(int)result);
    Loader::detachJNIEnv(attachedJni);
    return (int)result;
}

int JDvrFile::getAudioFormat() {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jint result = env->CallIntMethod(mJavaJDvrFile, gJDvrFileCtx.getAudioFormatMID);
    //ALOGD("%s, returns %d",__func__,(int)result);
    Loader::detachJNIEnv(attachedJni);
    return (int)result;
}

int JDvrFile::getAudioMIMEType(char* buf, int buf_len) {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jstring result = (jstring)env->CallObjectMethod(mJavaJDvrFile, gJDvrFileCtx.getAudioMIMETypeMID);
    const char* str = env->GetStringUTFChars(result,0);
    //ALOGD("%s, returns %s",__func__,str);
    strncpy(buf,str,buf_len);
    env->ReleaseStringUTFChars(result,str);
    env->DeleteLocalRef(result);
    Loader::detachJNIEnv(attachedJni);
    return (buf_len>0) ? JNI_OK : JNI_ERR;
}

bool JDvrFile::isEncrypted() {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrFile, gJDvrFileCtx.isEncryptedMID);
    //ALOGD("%s, returns %d",__func__,(int)result);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

void JDvrFile::close()
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    env->CallVoidMethod(mJavaJDvrFile,gJDvrFileCtx.closeMID);
    Loader::detachJNIEnv(attachedJni);
}

bool JDvrFile::remove(jstring path_prefix)
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return false;
    }
    jboolean result = env->CallStaticBooleanMethod(gJDvrFileCls,gJDvrFileCtx.removeMID,path_prefix);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

// JDvrRecorder
JDvrRecorder::JDvrRecorder(jobject tuner, jobject file,
        int recorder_buffer_size, int filter_buffer_size, int segment_size,
        bool encrypting, int enc_mode, int block_size, on_recorder_event_callback callback)
: mJavaJDvrRecorder(NULL), mSettings(NULL), mCallback(NULL)
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == NULL) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return;
    }
    if (callback == NULL) {
        ALOGE("Given callback is NULL");
        Loader::detachJNIEnv(attachedJni);
        return;
    }
    ALOGD("%s, tuner:%p, file:%p, recorder_buffer_size:%d, filter_buffer_size:%d, "
            "segment_size:%d, encrypting:%d, enc_mode:%d, block_size:%d, callback:%p",
            __PRETTY_FUNCTION__,tuner,file,recorder_buffer_size,filter_buffer_size,
            segment_size,encrypting,enc_mode,block_size,callback);
    mCallback = callback;
    jobject settings = env->NewObject(gJDvrRecorderSettingsCls, gJDvrRecorderSettingsCtx.constructorMID);
    if (settings == NULL) {
        ALOGE("Failed to create JDvrRecorderSettings jobject");
        Loader::detachJNIEnv(attachedJni);
        return;
    }
    if (recorder_buffer_size > 0) {
        env->SetIntField(settings,gJDvrRecorderSettingsCtx.recorderBufferSizeField,recorder_buffer_size);
    }
    if (filter_buffer_size > 0) {
        env->SetIntField(settings,gJDvrRecorderSettingsCtx.filterBufferSizeField,filter_buffer_size);
    }
    if (segment_size > 0) {
        env->SetIntField(settings,gJDvrRecorderSettingsCtx.segmentSizeField,segment_size);
    }
    env->SetBooleanField(settings,gJDvrRecorderSettingsCtx.dvrEncryptingField,encrypting);
    if (encrypting) {
        env->SetIntField(settings,gJDvrRecorderSettingsCtx.dvrEncModeField,enc_mode);
        if (block_size > 0) {
            env->SetIntField(settings,gJDvrRecorderSettingsCtx.dvrBlockSizeField,block_size);
        }
    }
    mSettings = MakeGlobalRefOrDie(env, settings);
    env->DeleteLocalRef(settings);
    jobject recorder = env->NewObject(gJDvrRecorderCls, gJDvrRecorderCtx.constructorMID,
            tuner, file, mSettings, NULL, NULL);
    if (recorder == NULL) {
        ALOGE("Failed to create JDvrRecorder jobject");
        Loader::detachJNIEnv(attachedJni);
        return;
    }
    mJavaJDvrRecorder = MakeGlobalRefOrDie(env, recorder);
    env->DeleteLocalRef(recorder);
    Loader::detachJNIEnv(attachedJni);
}

JDvrRecorder::~JDvrRecorder() {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    env->DeleteGlobalRef(mJavaJDvrRecorder);
    mJavaJDvrRecorder = NULL;
    env->DeleteGlobalRef(mSettings);
    mSettings = NULL;
    Loader::detachJNIEnv(attachedJni);
}

void JDvrRecorder::callback(am_dvr_recorder_event event,void* event_data)
{
    mCallback(this,event,event_data);
}

bool JDvrRecorder::addStream(int pid, int type, int format)
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrRecorder, gJDvrRecorderCtx.addStreamMID,
            pid, (int)type, format);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrRecorder::removeStream(int pid)
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrRecorder, gJDvrRecorderCtx.removeStreamMID, pid);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrRecorder::start()
{
    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrRecorder, gJDvrRecorderCtx.startMID);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrRecorder::pause()
{
    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrRecorder, gJDvrRecorderCtx.pauseMID);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrRecorder::stop()
{
    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrRecorder, gJDvrRecorderCtx.stopMID);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrRecorder::sendMessage(uint16_t msg, uint64_t param1, uint64_t param2)
{
    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jobject jMessage = env->NewObject(gMessageCls,gMessageCtx.constructorMID);
    env->SetIntField(jMessage,gMessageCtx.whatField,(jint)msg);
    jboolean result = JNI_FALSE;
    if (msg == 0x110) { // CAS_STATUS_PVR_METADATA
        env->SetIntField(jMessage,gMessageCtx.arg1Field,(jint)0);
        env->SetIntField(jMessage,gMessageCtx.arg2Field,(jint)param2);
        env->SetObjectField(jMessage,gMessageCtx.objField,env->NewStringUTF((char*)param1));
    }
    result = env->CallBooleanMethod(mJavaJDvrRecorder, gJDvrRecorderCtx.sendMessageMID, jMessage);
    env->DeleteLocalRef(jMessage);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

// JNIJDvrRecorderListener native
static jint native_notifyJDvrRecorderEvent(JNIEnv *env, jobject jListener,
        jobject jRecorder, jobject jMessage)
{
    jint what = env->GetIntField(jMessage,gMessageCtx.whatField);
    jint arg1 = env->GetIntField(jMessage,gMessageCtx.arg1Field);
    jint arg2 = env->GetIntField(jMessage,gMessageCtx.arg2Field);
    jobject obj = env->GetObjectField(jMessage,gMessageCtx.objField);
    //ALOGD("%s, jRecorder:%p, what:%d, arg1:%d, arg2:%d",__func__,jRecorder,what,arg1,arg2);
    auto it = find_if(vecDvrRecorders.begin(),vecDvrRecorders.end(),[&](am_dvr_recorder_handle h){
            return env->IsSameObject(jRecorder,((JDvrRecorder*)h)->getJObject());
            });
    if (it == vecDvrRecorders.end()) {
        ALOGE("%s, input jRecorder is invalid",__func__);
        return -1;
    }
    if (what == AM_DVR_RECORDER_EVENT_PROGRESS) {
        auto pEvt = new am_dvr_recording_progress;
        pEvt->sessionNumber = env->GetIntField(obj,gRecordingProgressCtx.sessionNumberField);
        pEvt->state = env->GetIntField(obj,gRecordingProgressCtx.stateField);
        pEvt->duration = env->GetLongField(obj,gRecordingProgressCtx.durationField);
        pEvt->startTime = env->GetLongField(obj,gRecordingProgressCtx.startTimeField);
        pEvt->endTime = env->GetLongField(obj,gRecordingProgressCtx.endTimeField);
        pEvt->numberOfSegments = env->GetIntField(obj,gRecordingProgressCtx.numberOfSegmentsField);
        pEvt->firstSegmentId = env->GetIntField(obj,gRecordingProgressCtx.firstSegmentIdField);
        pEvt->lastSegmentId = env->GetIntField(obj,gRecordingProgressCtx.lastSegmentIdField);
        pEvt->size = env->GetLongField(obj,gRecordingProgressCtx.sizeField);
        ((JDvrRecorder*)(*it))->callback((am_dvr_recorder_event)what,pEvt);
    } else if (what == AM_DVR_RECORDER_EVENT_STOPPING_STATE) {
        ((JDvrRecorder*)(*it))->callback((am_dvr_recorder_event)what,(void*)arg1);
    } else if (what == AM_DVR_RECORDER_EVENT_IO_ERROR) {
        ((JDvrRecorder*)(*it))->callback((am_dvr_recorder_event)what,(void*)arg1);
    } else {
        ((JDvrRecorder*)(*it))->callback((am_dvr_recorder_event)what,nullptr);
    }
    return 0;
}

// JNIJDvrPlayerListener native
static jint native_notifyJDvrPlayerEvent(JNIEnv *env, jobject jListener,
        jobject jPlayer, jobject jMessage)
{
    jint what = env->GetIntField(jMessage,gMessageCtx.whatField);
    jint arg1 = env->GetIntField(jMessage,gMessageCtx.arg1Field);
    jint arg2 = env->GetIntField(jMessage,gMessageCtx.arg2Field);
    jobject obj = env->GetObjectField(jMessage,gMessageCtx.objField);
    //ALOGD("%s, jRecorder:%p, what:%d, arg1:%d, arg2:%d",__func__,jRecorder,what,arg1,arg2);
    auto it = find_if(vecDvrPlayers.begin(),vecDvrPlayers.end(),[&](am_dvr_player_handle h){
            return env->IsSameObject(jPlayer,((JDvrPlayer*)h)->getJObject());
            });
    if (it == vecDvrPlayers.end()) {
        ALOGE("%s, input jPlayer is invalid",__func__);
        return -1;
    }
    if (what == AM_DVR_PLAYER_EVENT_PROGRESS) {
        am_dvr_playback_progress event;
        event.sessionNumber = env->GetIntField(obj,gPlaybackProgressCtx.sessionNumberField);
        event.state = env->GetIntField(obj,gPlaybackProgressCtx.stateField);
        event.speed = env->GetDoubleField(obj,gPlaybackProgressCtx.speedField);
        event.currTime = env->GetLongField(obj,gPlaybackProgressCtx.currTimeField);
        event.startTime = env->GetLongField(obj,gPlaybackProgressCtx.startTimeField);
        event.endTime = env->GetLongField(obj,gPlaybackProgressCtx.endTimeField);
        event.duration = env->GetLongField(obj,gPlaybackProgressCtx.durationField);
        event.currSegmentId = env->GetIntField(obj,gPlaybackProgressCtx.currSegmentIdField);
        event.firstSegmentId = env->GetIntField(obj,gPlaybackProgressCtx.firstSegmentIdField);
        event.lastSegmentId = env->GetIntField(obj,gPlaybackProgressCtx.lastSegmentIdField);
        event.numberOfSegments = env->GetIntField(obj,gPlaybackProgressCtx.numberOfSegmentsField);
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        event.updateTime = ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
        ((JDvrPlayer*)(*it))->callback((am_dvr_player_event)what,(void*)&event);
    } else if (what == AM_DVR_PLAYER_EVENT_CAS_METADATA) {
        jstring jstr = (jstring)obj;
        const char* cstr = env->GetStringUTFChars(jstr,0);
        auto event = std::make_pair(arg1,cstr);
        ((JDvrPlayer*)(*it))->callback((am_dvr_player_event)what,(void*)&event);
        env->ReleaseStringUTFChars(jstr,cstr);
    } else {
        ((JDvrPlayer*)(*it))->callback((am_dvr_player_event)what,nullptr);
    }
    return 0;
}

JDvrPlayer::JDvrPlayer(jobject asplayer, jobject file, jobject settings, on_player_event_callback callback)
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return;
    }
    if (callback == nullptr) {
        ALOGE("Given callback is NULL");
        Loader::detachJNIEnv(attachedJni);
        return;
    }
    mCallback = callback;
    ALOGD("%s, asplayer:%p, file:%p, settings:%p, callback:%p",
            __PRETTY_FUNCTION__,asplayer,file,settings,callback);
    jobject player = env->NewObject(gJDvrPlayerCls, gJDvrPlayerCtx.constructorMID,
            asplayer, file, settings, NULL, NULL);
    if (player != NULL) {
        mJavaJDvrPlayer = MakeGlobalRefOrDie(env, player);
        ALOGD("Keep Java JDvrPlayer:%p in JNI",mJavaJDvrPlayer);
        env->DeleteLocalRef(player);
    }
    Loader::detachJNIEnv(attachedJni);
}

JDvrPlayer::~JDvrPlayer() {
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    env->DeleteGlobalRef(mJavaJDvrPlayer);
    mJavaJDvrPlayer = NULL;
    Loader::detachJNIEnv(attachedJni);
}

void JDvrPlayer::callback(am_dvr_player_event event,void* event_data)
{
    mCallback(this,event,event_data);
}

bool JDvrPlayer::play()
{
    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrPlayer, gJDvrPlayerCtx.playMID);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrPlayer::pause()
{
    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrPlayer, gJDvrPlayerCtx.pauseMID);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrPlayer::stop()
{
    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrPlayer, gJDvrPlayerCtx.stopMID);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrPlayer::seek(int seconds)
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrPlayer, gJDvrPlayerCtx.seekMID, seconds);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrPlayer::setSpeed(double speed)
{
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jboolean result = env->CallBooleanMethod(mJavaJDvrPlayer, gJDvrPlayerCtx.setSpeedMID, speed);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

bool JDvrPlayer::sendMessage(uint16_t msg, uint64_t param1, uint64_t param2)
{
    ALOGD("%s, enter",__PRETTY_FUNCTION__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    jobject jMessage = env->NewObject(gMessageCls,gMessageCtx.constructorMID);
    env->SetIntField(jMessage,gMessageCtx.whatField,(jint)msg);
    jboolean result = JNI_FALSE;
    if (msg == 0x213) { // CAS_STATUS_METADATA_UPDATE
        env->SetIntField(jMessage,gMessageCtx.arg1Field,(jint)0);
        env->SetIntField(jMessage,gMessageCtx.arg2Field,(jint)param2);
        env->SetObjectField(jMessage,gMessageCtx.objField,env->NewStringUTF((char*)param1));
    }
    result = env->CallBooleanMethod(mJavaJDvrPlayer, gJDvrPlayerCtx.sendMessageMID, jMessage);
    env->DeleteLocalRef(jMessage);
    Loader::detachJNIEnv(attachedJni);
    return (bool)result;
}

