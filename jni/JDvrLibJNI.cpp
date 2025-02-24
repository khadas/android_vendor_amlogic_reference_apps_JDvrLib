#include "log.h"
#include "JDvrLibJNI.h"
#include "Loader.h"

#include <vector>
#include <algorithm>
#include <cstdlib>

using namespace std;

extern vector<am_dvr_file_handle> vecDvrFiles;
extern vector<am_dvr_recorder_handle> vecDvrRecorders;
extern vector<am_dvr_player_handle> vecDvrPlayers;

static void print_and_clear_exception(JNIEnv *env);

am_dvr_result
AmDvr_registerJNI(JNIEnv *env)
{
    ALOGI("%s, enter",__func__);
    if (env == nullptr) {
        return JDVRLIB_JNI_ERR;
    }
    Loader::initJDvrLibJNI(env);
    return JDVRLIB_JNI_OK;
}

// AmDvr_File_*
am_dvr_result
AmDvr_File_create1(
        const char* path_prefix,
        bool trunc,
        am_dvr_file_handle *phandle)
{
    ALOGI("%s, enter",__func__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An unhandled exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        abort();
    }
    jboolean jtrunc = (trunc ? JNI_TRUE : JNI_FALSE);
    auto handle = new JDvrFile(env->NewStringUTF(path_prefix),jtrunc);
    if (handle == nullptr) {
        *phandle = nullptr;
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    vecDvrFiles.push_back(handle);
    *phandle = handle;
    Loader::detachJNIEnv(attachedJni);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_create2(
        const char* path_prefix,
        long limit_size,
        int limit_seconds,
        bool trunc,
        am_dvr_file_handle *phandle)
{
    ALOGI("%s, enter",__func__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An unhandled exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        abort();
    }
    jboolean jtrunc = (trunc ? JNI_TRUE : JNI_FALSE);
    auto handle = new JDvrFile(env->NewStringUTF(path_prefix),limit_size,limit_seconds,jtrunc);
    if (handle == nullptr) {
        *phandle = nullptr;
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    vecDvrFiles.push_back(handle);
    *phandle = handle;
    Loader::detachJNIEnv(attachedJni);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_create3(
        const char* path_prefix,
        am_dvr_file_handle *phandle)
{
    ALOGI("%s, enter",__func__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An unhandled exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        abort();
    }
    auto handle = new JDvrFile(env->NewStringUTF(path_prefix));
    if (handle == nullptr) {
        *phandle = nullptr;
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    vecDvrFiles.push_back(handle);
    *phandle = handle;
    Loader::detachJNIEnv(attachedJni);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_destroy (
        am_dvr_file_handle handle)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    p->close();
    ALOGD("%s, delete %p",__func__,p);
    delete p;
    vecDvrFiles.erase(it);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_isTimeshift (
        am_dvr_file_handle handle,
        bool* pstatus)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (pstatus == nullptr) {
        ALOGE("%s, given bool pointer %p is invalid",__func__,pstatus);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *pstatus = p->isTimeshift();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_duration(
        am_dvr_file_handle handle,
        int64_t* pduration)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (pduration == nullptr) {
        ALOGE("%s, given long pointer %p is invalid",__func__,pduration);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *pduration = p->duration();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_duration2(
        const uint8_t* path_prefix,
        int64_t* pduration)
{
    ALOGI("%s, enter",__func__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    *pduration = JDvrFile::duration2(env->NewStringUTF((const char*)path_prefix));
    Loader::detachJNIEnv(attachedJni);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_size(
        am_dvr_file_handle handle,
        int64_t* psize)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (psize == nullptr) {
        ALOGE("%s, given long pointer %p is invalid",__func__,psize);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *psize = p->size();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_size2(
        const uint8_t* path_prefix,
        int64_t* psize)
{
    //ALOGI("%s, enter",__func__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    *psize = JDvrFile::size2(env->NewStringUTF((const char*)path_prefix));
    ALOGI("%s, path:%s, size:%lldMB",__func__,path_prefix,*psize>>20);
    Loader::detachJNIEnv(attachedJni);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getPlayingTime(
        am_dvr_file_handle handle,
        int64_t* ptime)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (ptime == nullptr) {
        ALOGE("%s, given long pointer %p is invalid",__func__,ptime);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *ptime = p->getPlayingTime();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getStartTime(
        am_dvr_file_handle handle,
        int64_t* ptime)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (ptime == nullptr) {
        ALOGE("%s, given long pointer %p is invalid",__func__,ptime);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *ptime = p->getStartTime();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getCurrSegmentId(
        am_dvr_file_handle handle,
        int32_t* pid)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (pid == nullptr) {
        ALOGE("%s, given int pointer %p is invalid",__func__,pid);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *pid = p->getSegmentIdBeingRead();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getFirstSegmentId(
        am_dvr_file_handle handle,
        int32_t* pid)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (pid == nullptr) {
        ALOGE("%s, given int pointer %p is invalid",__func__,pid);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *pid = p->getFirstSegmentId();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getLastSegmentId(
        am_dvr_file_handle handle,
        int32_t* pid)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (pid == nullptr) {
        ALOGE("%s, given int pointer %p is invalid",__func__,pid);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *pid = p->getLastSegmentId();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getNumberOfSegments(
        am_dvr_file_handle handle,
        int32_t* pnumber)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (pnumber == nullptr) {
        ALOGE("%s, given int pointer %p is invalid",__func__,pnumber);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *pnumber = p->getNumberOfSegments();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getVideoPID(
        am_dvr_file_handle handle,
        int* ppid)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (ppid == nullptr) {
        ALOGE("%s, given int pointer %p is invalid",__func__,ppid);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *ppid  = p->getVideoPID();
    ALOGD("%s, got video PID %d",__func__,*ppid);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getVideoFormat(
        am_dvr_file_handle handle,
        int* pformat)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (pformat == nullptr) {
        ALOGE("%s, given int pointer %p is invalid",__func__,pformat);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *pformat = p->getVideoFormat();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getVideoMIMEType(
        am_dvr_file_handle handle,
        char* buf,
        int buf_len)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    int ret = p->getVideoMIMEType(buf,buf_len);
    return (ret>0) ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_File_getAudioPID(
        am_dvr_file_handle handle,
        int* ppid)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (ppid == nullptr) {
        ALOGE("%s, given int pointer %p is invalid",__func__,ppid);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *ppid  = p->getAudioPID();
    ALOGD("%s, got audio PID %d",__func__,*ppid);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getAudioFormat(
        am_dvr_file_handle handle,
        int* pformat)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    if (pformat == nullptr) {
        ALOGE("%s, given int pointer %p is invalid",__func__,pformat);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *pformat = p->getAudioFormat();
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_File_getAudioMIMEType(
        am_dvr_file_handle handle,
        char* buf,
        int buf_len)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    int ret = p->getAudioMIMEType(buf,buf_len);
    return (ret>0) ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_File_isEncrypted(
        am_dvr_file_handle handle,
        uint8_t* pencrypted)
{
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    *pencrypted = (uint8_t)p->isEncrypted();
    return JDVRLIB_JNI_OK;
}

// AmDvr_Recorder_*
am_dvr_result
AmDvr_Recorder_create (
        am_dvr_recorder_init_params *params,
        am_dvr_recorder_handle *phandle)
{
    ALOGD("%s, enter",__func__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An unhandled exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        abort();
    }
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),params->jdvrfile_handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,params->jdvrfile_handle);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    auto handle = new JDvrRecorder(params->tuner, p->getJObject(),
            params->recorder_buffer_size, params->filter_buffer_size, params->segment_size,
            params->encrypting, params->enc_mode, params->block_size, params->callback);
    if (handle == nullptr) {
        *phandle = nullptr;
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    vecDvrRecorders.push_back(handle);
    *phandle = handle;
    Loader::detachJNIEnv(attachedJni);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_Recorder_destroy (
        am_dvr_recorder_handle handle)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrRecorders.begin(),vecDvrRecorders.end(),handle);
    if (it == vecDvrRecorders.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrRecorder* p = (JDvrRecorder*)*it;
    ALOGD("%s, delete %p",__func__,p);
    delete p;
    vecDvrRecorders.erase(it);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_Recorder_addStream (
        am_dvr_recorder_handle handle,
        int pid,
        am_dvr_stream_type type,
        int format)
{
    auto it = find(vecDvrRecorders.begin(),vecDvrRecorders.end(),handle);
    if (it == vecDvrRecorders.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrRecorder* p = (JDvrRecorder*)*it;
    bool ret = p->addStream(pid,(int)type,format);
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_Recorder_removeStream (
        am_dvr_recorder_handle handle,
        int pid)
{
    auto it = find(vecDvrRecorders.begin(),vecDvrRecorders.end(),handle);
    if (it == vecDvrRecorders.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrRecorder* p = (JDvrRecorder*)*it;
    bool ret = p->removeStream(pid);
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_Recorder_start (
        am_dvr_recorder_handle handle)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrRecorders.begin(),vecDvrRecorders.end(),handle);
    if (it == vecDvrRecorders.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrRecorder* p = (JDvrRecorder*)*it;
    bool ret = p->start();
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_Recorder_pause (
        am_dvr_recorder_handle handle)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrRecorders.begin(),vecDvrRecorders.end(),handle);
    if (it == vecDvrRecorders.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrRecorder* p = (JDvrRecorder*)*it;
    bool ret = p->pause();
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_Recorder_stop (
        am_dvr_recorder_handle handle)
{
    ALOGD("%s, enter",__func__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An unhandled exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        abort();
    }
    auto it = find(vecDvrRecorders.begin(),vecDvrRecorders.end(),handle);
    if (it == vecDvrRecorders.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    JDvrRecorder* p = (JDvrRecorder*)*it;
    if (!p->stop()) {
        if (env->ExceptionCheck()) {
            ALOGE("An exception is detected at %s:%d",__func__,__LINE__);
            print_and_clear_exception(env);
        }
        ALOGE("%s, JDvrRecorder didn't stop successfully. Abort here",__func__);
        abort();
    }
    Loader::detachJNIEnv(attachedJni);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_Recorder_sendMessage (
        am_dvr_recorder_handle handle,
        uint16_t msg,
        uint64_t param1,
        uint64_t param2)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrRecorders.begin(),vecDvrRecorders.end(),handle);
    if (it == vecDvrRecorders.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrRecorder* p = (JDvrRecorder*)*it;
    bool ret = p->sendMessage(msg,param1,param2);
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

// AmDvr_Player_*
am_dvr_result
AmDvr_Player_create (
        am_dvr_player_init_params *params,
        am_dvr_player_handle *phandle)
{
    ALOGD("%s, enter",__func__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An unhandled exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        abort();
    }
    auto it = find(vecDvrFiles.begin(),vecDvrFiles.end(),params->jdvrfile_handle);
    if (it == vecDvrFiles.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,params->jdvrfile_handle);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    JDvrFile* p = (JDvrFile*)*it;
    auto handle = new JDvrPlayer(params->asplayer,p->getJObject(),params->settings,params->callback);
    if (handle == nullptr) {
        *phandle = nullptr;
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    if (env->ExceptionCheck()) {
        ALOGE("An exception is detected at %s:%d",__func__,__LINE__);
        print_and_clear_exception(env);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    vecDvrPlayers.push_back(handle);
    *phandle = handle;
    Loader::detachJNIEnv(attachedJni);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_Player_destroy (
        am_dvr_player_handle handle)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrPlayers.begin(),vecDvrPlayers.end(),handle);
    if (it == vecDvrPlayers.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrPlayer* p = (JDvrPlayer*)*it;
    ALOGD("%s, delete %p",__func__,p);
    delete p;
    vecDvrPlayers.erase(it);
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_Player_play (
        am_dvr_player_handle handle)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrPlayers.begin(),vecDvrPlayers.end(),handle);
    if (it == vecDvrPlayers.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrPlayer* p = (JDvrPlayer*)*it;
    bool ret = p->play();
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_Player_pause (
        am_dvr_player_handle handle)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrPlayers.begin(),vecDvrPlayers.end(),handle);
    if (it == vecDvrPlayers.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrPlayer* p = (JDvrPlayer*)*it;
    bool ret = p->pause();
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_Player_stop (
        am_dvr_player_handle handle)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrPlayers.begin(),vecDvrPlayers.end(),handle);
    if (it == vecDvrPlayers.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrPlayer* p = (JDvrPlayer*)*it;
    if (!p->stop()) {
        ALOGE("%s, JDvrPlayer didn't stop successfully. Abort here",__func__);
        abort();
    }
    return JDVRLIB_JNI_OK;
}

am_dvr_result
AmDvr_Player_seek (
        am_dvr_player_handle handle,
        int seconds)
{
    auto it = find(vecDvrPlayers.begin(),vecDvrPlayers.end(),handle);
    if (it == vecDvrPlayers.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrPlayer* p = (JDvrPlayer*)*it;
    bool ret = p->seek(seconds);
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_Player_setSpeed (
        am_dvr_player_handle handle,
        double speed)
{
    auto it = find(vecDvrPlayers.begin(),vecDvrPlayers.end(),handle);
    if (it == vecDvrPlayers.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrPlayer* p = (JDvrPlayer*)*it;
    bool ret = p->setSpeed(speed);
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_Player_sendMessage (
        am_dvr_player_handle handle,
        uint16_t msg,
        uint64_t param1,
        uint64_t param2)
{
    ALOGD("%s, enter",__func__);
    auto it = find(vecDvrPlayers.begin(),vecDvrPlayers.end(),handle);
    if (it == vecDvrPlayers.end()) {
        ALOGE("%s, given handle %p is invalid",__func__,handle);
        return JDVRLIB_JNI_ERR;
    }
    JDvrPlayer* p = (JDvrPlayer*)*it;
    bool ret = p->sendMessage(msg,param1,param2);
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

am_dvr_result
AmDvr_deleteRecord (const char *path_prefix)
{
    ALOGI("%s, enter",__func__);
    bool attachedJni = false;
    JNIEnv *env = Loader::getOrAttachJNIEnv(&attachedJni);
    if (env == nullptr) {
        ALOGE("Failed to get JNIEnv* at %s:%d",__func__,__LINE__);
        Loader::detachJNIEnv(attachedJni);
        return JDVRLIB_JNI_ERR;
    }
    bool ret = JDvrFile::remove(env->NewStringUTF(path_prefix));
    Loader::detachJNIEnv(attachedJni);
    return ret ? JDVRLIB_JNI_OK : JDVRLIB_JNI_ERR;
}

static void print_and_clear_exception(JNIEnv *env) {
    jthrowable exception = env->ExceptionOccurred();
    env->ExceptionClear();

    jclass exceptionClass = env->GetObjectClass(exception);

    jmethodID toString = env->GetMethodID(exceptionClass, "toString", "()Ljava/lang/String;");
    jstring message = (jstring)env->CallObjectMethod(exception, toString);
    const char* cMessage = env->GetStringUTFChars(message, NULL);
    ALOGE("| printing exception message:%s",cMessage);
    env->ReleaseStringUTFChars(message, cMessage);

    jmethodID getStackTrace = env->GetMethodID(exceptionClass, "getStackTrace", "()[Ljava/lang/StackTraceElement;");
    jobjectArray stackTrace = (jobjectArray)env->CallObjectMethod(exception, getStackTrace);
    jsize stackTraceLength = env->GetArrayLength(stackTrace);
    ALOGE("| printing exception call stack");
    for (jsize i = 0; i < stackTraceLength; i++) {
        jobject frame = env->GetObjectArrayElement(stackTrace, i);
        jclass frameClass = env->GetObjectClass(frame);
        jmethodID toString = env->GetMethodID(frameClass, "toString", "()Ljava/lang/String;");
        jstring frameString = (jstring)env->CallObjectMethod(frame, toString);
        const char *frameChars = env->GetStringUTFChars(frameString, NULL);
        ALOGE("| %s", frameChars);
        env->ReleaseStringUTFChars(frameString, frameChars);
    }
}

