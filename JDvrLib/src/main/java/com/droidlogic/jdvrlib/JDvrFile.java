package com.droidlogic.jdvrlib;

import android.os.SystemClock;
import android.util.JsonReader;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.droidlogic.jdvrlib.JDvrCommon.*;
import com.droidlogic.jdvrlib.JDvrRecorder.JDvrStreamInfo;

public class JDvrFile {
    private static class JDvrStatFileInfo {
        long size;
        long duration;
        long packets;
        int first_segment_id;
        int last_segment_id;
        long limit_size;
        int limit_duration;
        boolean encrypted;
        int enc_mode;
        int block_size;
    }
    final static private String TAG = JDvrFile.class.getSimpleName();
    final private String mPathPrefix;
    final private int mType;  // 0: for normal recording, 1: for timeshift recording, 2: for playback
    private long mLimitSize = Long.MAX_VALUE;
    private int mLimitSeconds = Integer.MAX_VALUE;
    private final ArrayList<JDvrSegment> mSegments = new ArrayList<>();
    final private String mStatPath;
    final private String mListPath;
    final private String mLockPath;
    FileChannel mLockChannel;
    FileLock mLock;
    private long mTimestampOfLastWriteIndex = 0;
    private long mAccumulatedDuration = 0;
    private long mTimestampOfOrigin = 0;
    final public static int mMinIndexInterval = 300;  // in ms
    final public static int mPtsMargin = mMinIndexInterval * 90 * 4;  // in 90KHz
    private ArrayList<JDvrStreamInfo> mCurrentRecordingStreams = new ArrayList<>();
    private boolean mPidHasChanged = false;
    private final Comparator<JDvrSegment> mStartTimeCmp = Comparator.comparingLong(JDvrSegment::getStartTime);
    private int mSegmentIdBeingRead = 0;
    private int mLastFixedSegmentId = -1;
    private String mCurrCASMetaData = "";
    private final ArrayList<String> mRecentCASMetaDataLines = new ArrayList<>();
    private final int[] mCASMetaDataLineLengths = new int[3];
    private long mCASAreaEndOffset = 0;
    private boolean mStatHeaderLoaded = false;
    private String mFixedListContent = "";
    private long mFixedDuration = 0;
    private long mFixedSize = 0;
    // Drm related
    private boolean mEncrypted = false;
    private int mEncMode = 0;
    private int mBlockSize = 0;
    private final ArrayList<JDvrSegment.JDvrNewlyReadIndex> mOngoingIndexArray = new ArrayList<>();    // for playback
    private final ArrayList<Integer> mOngoingSeekArray = new ArrayList<>();
    private String mListContentFromRecorder = "";
    private final Pattern mListContentPattern = Pattern.compile("((\\d+),(\\d+),(\\d+)\\n)+", Pattern.DOTALL);

    // Public APIs
    /**
     * Constructs a JDvrFile instance for normal recording.
     * A JDvrFile object represents a PVR recording which consists of a series of associated files
     * like ts, index, status and list files.
     *
     * @param path_prefix The path prefix of a recording. All the associated files use the prefix
     *                    as part of their file path.
     * @param trunc whether to clean the recording if it already exists.
     */
    public JDvrFile(String path_prefix, boolean trunc) {
        mType = 0;
        final String dirname = path_prefix.substring(0,path_prefix.lastIndexOf('/'));
        File dir = new File(dirname);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new RuntimeException("Unable to create " + dir.getAbsolutePath());
        }
        mPathPrefix = path_prefix;
        mStatPath = mPathPrefix + ".stat";
        mListPath = mPathPrefix + ".list";
        mLockPath = mPathPrefix + ".lock";
        commonProcedure(trunc);
    }
    /**
     * Constructs a JDvrFile instance for timeshift recording.
     * A JDvrFile object represents a PVR recording which consists of a series of associated files
     * like ts, index, status and list files.
     *
     * @param path_prefix The path prefix of a recording. All the associated files use the prefix
     *                    as part of their file path.
     * @param limit_size Limited recording size in bytes. If recording reaches the limitation,
     *                   the earliest segment of the recording will be removed to make some room.
     * @param limit_seconds Limited recording duration in seconds. If recording reaches the limitation,
     *                   the earliest segment of the recording will be removed to make some room.
     * @param trunc whether to clean the recording if it already exists.
     */
    public JDvrFile(String path_prefix, long limit_size, int limit_seconds, boolean trunc) {
        mType = 1;
        final String dirname = path_prefix.substring(0,path_prefix.lastIndexOf('/'));
        File dir = new File(dirname);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new RuntimeException("Unable to create " + dir.getAbsolutePath());
        }
        mLimitSize = (limit_size == 0 ? Long.MAX_VALUE : Math.abs(limit_size));
        mLimitSeconds = (limit_seconds == 0 ? Integer.MAX_VALUE : Math.abs(limit_seconds));
        mPathPrefix = path_prefix;
        mStatPath = mPathPrefix + ".stat";
        mListPath = mPathPrefix + ".list";
        mLockPath = mPathPrefix + ".lock";
        commonProcedure(trunc);
    }
    /**
     * Constructs a JDvrFile instance for playback.
     * A JDvrFile object represents a PVR recording which consists of a series of associated files
     * like ts, index, status and list files.
     *
     * @param path_prefix The path prefix of a recording. All the associated files use the prefix
     *                    as part of their file path.
     */
    public JDvrFile(String path_prefix) {
        mType = 2;
        final String dirname = path_prefix.substring(0,path_prefix.lastIndexOf('/'));
        File dir = new File(dirname);
        if (!dir.exists()) {
            throw new RuntimeException("Unable to visit " + dir.getAbsolutePath());
        }
        mPathPrefix = path_prefix;
        mStatPath = mPathPrefix + ".stat";
        mListPath = mPathPrefix + ".list";
        mLockPath = mPathPrefix + ".lock";
        if (!createLockIfNotExist(mLockPath)) {
            throw new RuntimeException("Cannot create .lock file");
        }
        try {
            mLockChannel = new RandomAccessFile(mLockPath, "rw").getChannel();
            Log.d(TAG,"lock(100-200) for playback");
            mLock = mLockChannel.tryLock(100, 200, false);
            if (mLock == null) {
                throw new RuntimeException("Cannot acquire lock for playback");
            }
            File statFile = new File(mStatPath);
            if (!statFile.exists() || statFile.length() == 0) {
                repairFiles(path_prefix);
            }
            boolean success = false;
            for (int i = 0; i < 3; i++) {
                if (load()) {
                    success = true;
                    break;
                }
            }
            if (!success) {
                Log.d(TAG,"unlock(100-200) for playback");
                mLock.release();
                throw new RuntimeException("Fails to load recording files");
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
    public static void loadDvrJni() {
        Log.d(TAG, "loadDvrJni()");
        try {
            System.loadLibrary("jdvrlib-jni");
        } catch (UnsatisfiedLinkError e) {
            Log.d(TAG, "tuner JNI library not found!");
        }
    }
    private boolean load() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        if (mSegments.size() > 0) {
            return true;
        }
        Log.i(TAG,"loading recording " + mPathPrefix);
        final String listContent;
        final boolean fromRecorder = mListContentFromRecorder.length()>0;
        try {
            listContent = fromRecorder ? mListContentFromRecorder : new String(Files.readAllBytes(Paths.get(mListPath)));
        } catch (IOException e) {
            Log.e(TAG, "Exception at " + JDvrCommon.getCallerInfo(3) + ": " + e);
            e.printStackTrace();
            return false;
        }
        if (checkListContent(listContent)) {
            BufferedReader reader = new BufferedReader(new StringReader(listContent));
            try {
                JDvrSegment lastSeg = null;
                for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                    String[] tokens = line.split(",");
                    final int segment_id = Integer.parseInt(tokens[0]);
                    final long start_time = Long.parseLong(tokens[1]);
                    final long duration = Long.parseLong(tokens[2]);
                    JDvrSegment segment = new JDvrSegment(mPathPrefix, segment_id, (mType == 2 ? 1 : 0), 0);
                    segment.setStartTime(start_time);
                    segment.setDuration(duration);
                    Log.i(TAG,"adding seg#"+segment.id()+" in load() for "+(mType<2?"recording":"playback")+"(type:"+mType+") with initial startTime:"+segment.getStartTime()+", duration:"+segment.duration());
                    if (segment.error() > 0) {
                        return false;
                    }
                    mSegments.add(segment);
                    if (lastSeg != null) {
                        mFixedDuration += lastSeg.duration();
                        mLastFixedSegmentId = lastSeg.id();
                    }
                    lastSeg = segment;
                }
                if (lastSeg != null) {
                    lastSeg.setLastSegment(true);
                }
            } catch (IOException | NumberFormatException e) {
                Log.e(TAG, "Exception at " + JDvrCommon.getCallerInfo(3) + ": " + e);
                e.printStackTrace();
                return false;
            }
        } else {
            Log.e(TAG, "List content from *"+(fromRecorder?"RECORDER":"LIST FILE")+"* has formatting errors. content: "+listContent.replace('\n',';'));
            return false;
        }
        if (mSegments.size() == 0) {
            Log.e(TAG, "Fails to load any segment from list file");
            return false;
        }
        mSegmentIdBeingRead = mSegments.get(0).id();
        JDvrStatFileInfo info = parseStatFile(mStatPath);
        if (info == null) {
            Log.e(TAG,"load() fails due to bad .stat file");
            return false;
        }
        mLimitSize = (info.limit_size > 0 ? info.limit_size : Long.MAX_VALUE);
        mLimitSeconds = (info.limit_duration > 0 ? info.limit_duration : Integer.MAX_VALUE);
        mEncrypted = info.encrypted;
        mEncMode = info.enc_mode;
        mBlockSize = info.block_size;
        return true;
    }
    /**
     * Check if current recording file is for a timeshift recording/playback.
     *
     * @return true if it is for a timeshift recording/playback, or false if it is for a normal recording/playback.
     */
    public boolean isTimeshift() {
        final boolean cond1 = isEffectiveLimitSize(mLimitSize);
        final boolean cond2 = isEffectiveLimitDuration(mLimitSeconds);
        final boolean cond3 = (mType != 0);
        return (cond1 || cond2) && cond3;
    }
    /**
     * Get the full ts file path of a specific segment.
     * @param segment_id segment ID
     * @return The full path of ts file, or null if segment does not exist.
     */
    public String getTsFilename(int segment_id) {
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == segment_id)).findFirst().orElse(null);
        return (seg != null) ? seg.getTsPath() : null;
    }
    /**
     * Get the full index file path of a specific segment.
     * @param segment_id segment ID
     * @return The full path of index file, or null if segment does not exist.
     */
    public String getIndexFilename(int segment_id) {
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == segment_id)).findFirst().orElse(null);
        return (seg != null) ? seg.getIndexPath() : null;
    }
    /**
     * Get the path prefix in use.
     * @return the path prefix.
     */
    public String getPathPrefix() {
        return mPathPrefix;
    }
    /**
     * Add a new segment to the recording. It will be the last one at end of segments list.
     * @return new segment id
     */
    public int addSegment() {
        JDvrSegment lastSegment = null;
        final int len = mSegments.size();
        if (len>0) {
            lastSegment = mSegments.get(len-1);
        }
        final int newID = getLastSegmentId() + 1;
        JDvrSegment segment = new JDvrSegment(mPathPrefix, newID, (mType < 2) ? 0 : 1, 0);
        segment.setLastSegment(true);
        if (lastSegment != null) {
            lastSegment.setLastSegment(false);
            mFixedDuration += lastSegment.duration();
            mFixedSize += lastSegment.size();
            mFixedListContent += lastSegment.toString();
            mLastFixedSegmentId = lastSegment.id();
            segment.setStartTime(lastSegment.getStartTime()+lastSegment.duration());
        }
        mSegments.add(segment);
        Log.i(TAG,"add seg#"+segment.id()+" in addSegment() for "+(mType<2?"recording":"playback")+"(type:"+mType+") with initial startTime:"+segment.getStartTime()+", duration:"+segment.duration());
        return newID;
    }
    /**
     * Remove a specific segment from the recording.
     * @param segment_id the segment id to be removed.
     * @return true if operation is successful, or false if the segment does not exist.
     */
    public boolean removeSegment(int segment_id) {
        if (mType == 0) { throw new RuntimeException("Cannot do this under Normal Recording situation"); }
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == segment_id)).findFirst().orElse(null);
        if (seg == null) {
            return false;
        }
        mFixedDuration -= seg.duration();
        mFixedSize -= seg.size();
        final String toRemove = seg.toString();
        Log.d(TAG,"Removing \""+toRemove.trim()+"\" from list file");
        mFixedListContent = mFixedListContent.replace(toRemove, "");
        seg.close();
        if (mType == 1) {
            seg.delete();
        }
        mSegments.remove(seg);
        return true;
    }
    /**
     * Get first segment id of the recording.
     * @return first segment's segment id, or -1 if there is no segment at all.
     */
    public int getFirstSegmentId() {
        return (mSegments.size() > 0) ? mSegments.get(0).id() : -1;
    }
    /**
     * Get last segment id of the recording.
     * @return last segment's segment id, or -1 if there is no segment at all.
     */
    public int getLastSegmentId() {
        return (mSegments.size() > 0) ? mSegments.get(mSegments.size()-1).id() : -1;
    }
    /**
     * Get number of segments of the recording.
     * @return number of segments.
     */
    public int getNumberOfSegments() {
        return mSegments.size();
    }
    /**
     * Get the follower's id of a specific segment.
     * @param segment_id the referring segment id.
     * @return the segment id of its following segment, or -1 if the given segment does not exist.
     */
    public int getNextSegmentId(int segment_id) {
        final JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == segment_id)).findFirst().orElse(null);
        return (seg != null) ? seg.id() + 1 : -1;
    }
    /**
     * Get the start time of a recording.
     * Start time is relative to origin at which the recording was initially made. In line with
     * this, start time of a normal recording shall always be 0. Under timeshift situations, as
     * some of its oldest segments have been removed due to size/duration limitation, its start
     * time calculation need to consider all removed segments.
     *
     * @return the start time of a recording in ms.
     */
    public long getStartTime() {
        JDvrSegment segment = getFirstSegment();
        if (segment == null) {
            return -1;
        }
        return segment.getStartTime();
    }
    /**
     * Get the start time of a specific segment.
     *
     * @return the start time of a recording in ms or -1 if the segment doesn't exist.
     */
    public long getStartTime(int segment_id) {
        final JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == segment_id)).findFirst().orElse(null);
        return (seg != null) ? seg.getStartTime() : -1;
    }
    /**
     * Delete all associated files of a recording including ts/index/status/list.
     * A recording that is being recorded or played cannot be deleted.
     *
     * @return true if operation is successful, or false otherwise.
     */
    public boolean delete() {
        if (mLockChannel != null || mLock != null) {
            Log.e(TAG,"Cannot delete as JDvrFile seems still in use. Need to call JDvrFile.close.");
            return false;
        }
        return delete2(mPathPrefix);
    }
    /**
     * Delete all associated files of a recording including ts/index/status/list.
     * A recording that is being recorded or played cannot be deleted.
     * This is the static version of delete() that does not require to be used with associated
     * JDvrFile object for convenience.
     *
     * @param pathPrefix the path prefix of the recording to be removed.
     * @return true if operation is successful, or false otherwise.
     */
    public static boolean delete2(String pathPrefix) {
        final long ts1 = SystemClock.elapsedRealtime();
        final String lockPath = pathPrefix + ".lock";
        if (!createLockIfNotExist(lockPath)) {
            Log.e(TAG,"Cannot create .lock file");
            return false;
        }
        try {
            FileChannel lockChannel = new RandomAccessFile(lockPath, "rw").getChannel();
            Log.d(TAG,"lock(0-200) for delete");
            FileLock lock = lockChannel.tryLock(0,200,false);
            if (lock == null) {
                return false;
            }
            removeAssociatedFiles(pathPrefix);
            Log.d(TAG,"unlock(0-200) for delete");
            lock.release();
            lockChannel.close();
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
            return false;
        } catch (OverlappingFileLockException e) {
            Log.w(TAG,"trying to acquire a lock but it has already been held by other");
            return false;
        }
        File lockFile = new File(lockPath);
        lockFile.delete();
        final long ts2 = SystemClock.elapsedRealtime();
        final long diff = ts2 - ts1;
        Log.d(TAG, "JDvrFile.delete2 took " + diff + "ms");
        return true;
    }
    /**
     * Get recording size in bytes.
     * @return recording size in bytes.
     */
    public long size()
    {
        final int len = mSegments.size();
        return (len > 0) ? mFixedSize + mSegments.get(len-1).size() : 0L;
    }
    public static long size2(String pathPrefix) {
        final String statPath = pathPrefix + ".stat";
        File statFile = new File(statPath);
        if (!statFile.exists() || statFile.length() == 0) {
            repairFiles(pathPrefix);
        }
        JDvrStatFileInfo info = parseStatFile(statPath);
        return (info != null) ? info.size : 0L;
    }
    /**
     * Get recording duration in ms.
     * @return recording duration in ms.
     */
    public long duration()
    {
        if (mSegments.size() == 0) {
            return 0;
        }
        final JDvrSegment last = mSegments.get(mSegments.size()-1);
        return (last.id() > mLastFixedSegmentId) ? mFixedDuration+last.duration() : mFixedDuration;
    }
    public static long duration2(String pathPrefix) {
        final String statPath = pathPrefix + ".stat";
        File statFile = new File(statPath);
        if (!statFile.exists() || statFile.length() == 0) {
            repairFiles(pathPrefix);
        }
        JDvrStatFileInfo info = parseStatFile(statPath);
        return (info != null) ? info.duration : 0;
    }
    /**
     * Close all segment files including ts/index.
     */
    public void close() {
        if (mSegments.size() > 0) {
            if (mType<2) {
                try {
                    updateStatFile(false);
                    updateListFile(false);
                } catch (IOException e) {
                    Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                }
            }
            mSegments.forEach(JDvrSegment::close);
            mSegments.clear();
        }
        try {
            if (mLock.isValid()) {
                if (mType == 0) {
                    Log.d(TAG,"unlock for recording");
                } else if (mType == 1) {
                    Log.d(TAG, "unlock for timeshift recording");
                } else if (mType == 2) {
                    Log.d(TAG, "unlock for playback");
                }
                mLock.release();
                mLock = null;
            }
            if (mLockChannel != null) {
                mLockChannel.close();
                mLockChannel = null;
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
    public long getLimitSize() {
        return mLimitSize;
    }
    public int getLimitDuration() {
        return mLimitSeconds;
    }
    /**
     * Get video PID of the recording.
     *
     * @return the PID of video if successful or 0x1fff if failed.
     */
    public int getVideoPID() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == mSegmentIdBeingRead)).findFirst().orElse(null);
        return (seg != null) ? seg.getVideoPid() : 0x1fff;
    }
    /**
     * Get video MIME type of the recording.
     *
     * @return the MIME type string of video if successful or null if failed.
     */
    public String getVideoMIMEType() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == mSegmentIdBeingRead)).findFirst().orElse(null);
        return (seg != null) ? seg.getVideoMIMEType() : null;
    }
    /**
     * Get video format of the recording.
     *
     * @return the format of video if successful or VIDEO_FORMAT_UNDEFINED if failed.
     */
    public int getVideoFormat() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == mSegmentIdBeingRead)).findFirst().orElse(null);
        return (seg != null) ? seg.getVideoFormat() : JDvrVideoFormat.VIDEO_FORMAT_UNDEFINED;
    }
    /**
     * Get primary audio PID of the recording.
     *
     * @return the PID of audio if successful or 0x1fff if failed.
     */
    public int getAudioPID() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == mSegmentIdBeingRead)).findFirst().orElse(null);
        return (seg != null) ? seg.getAudioPID() : 0x1fff;
    }
    /**
     * Get primary audio MIME type of the recording.
     *
     * @return the MIME type string of audio if successful or null if failed.
     */
    public String getAudioMIMEType() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == mSegmentIdBeingRead)).findFirst().orElse(null);
        return (seg != null) ? seg.getAudioMIMEType() : null;
    }
    /**
     * Get audio format of the recording.
     *
     * @return the format of audio if successful or AUDIO_FORMAT_UNDEFINED if failed.
     */
    public int getAudioFormat() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == mSegmentIdBeingRead)).findFirst().orElse(null);
        return (seg != null) ? seg.getAudioFormat() : JDvrAudioFormat.AUDIO_FORMAT_UNDEFINED;
    }
    public void configDrm(boolean encrypted, int enc_mode, int block_size) {
        mEncrypted = encrypted;
        mEncMode = enc_mode;
        mBlockSize = block_size;
        Log.d(TAG,"DRM configDrm Encrypted:"+mEncrypted+", EncMode:"+mEncMode+", BlockSize:"+mBlockSize);
    }
    public boolean isEncrypted() {
        return mEncrypted;
    }
    public int getEncryptionMode() {
        return mEncMode;
    }
    public String getListContent() {
        if (mType == 2) { throw new RuntimeException("Cannot do this under Playback situation"); }
        return mListContentFromRecorder;
    }
    public void setListContent(String content) {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        mListContentFromRecorder = content;
    }

    // Private APIs
    public int write(byte[] buffer, int offset, int size, long pts, long duration, boolean is_iframe) throws IOException {
        if (mType == 2) { throw new RuntimeException("Cannot do this under Playback situation"); }
        final long curTs = SystemClock.elapsedRealtime();
        mAccumulatedDuration += duration;

        // 1. Add a segment if necessary
        {
            JDvrSegment lastSegment = null;
            final boolean cond1 = (mSegments.size() == 0);
            boolean cond2 = false;
            boolean cond3 = false;
            if (!cond1) {
                lastSegment = getLastSegment();
                cond2 = (lastSegment.size() + size > JDvrSegment.getMaxSegmentSize());
                cond3 = (lastSegment.duration() + duration > JDvrSegment.getMaxSegmentDuration() * 1000L);
            }
            if (cond1 || cond2 || cond3) {
                if (lastSegment != null) {
                    // write last index
                    final String line = String.format(Locale.US,"{\"time\":%d, \"offset\":%d, \"pts\":%d}\n",
                            lastSegment.duration()+mAccumulatedDuration,lastSegment.size(),pts);
                    lastSegment.writeIndex(line.getBytes(), line.length());
                    mTimestampOfLastWriteIndex = curTs;
                    mAccumulatedDuration = 0;
                    updateStatFile(false);
                    updateListFile(false);
                }
                addSegment();
                if (cond1) {
                    mTimestampOfOrigin = curTs;
                    Log.d(TAG,"Origin timestamp is " + mTimestampOfOrigin);
                }
            }
        }
        // 2. Remove a segment if necessary
        {
            final boolean cond1 = (size()+size > mLimitSize);
            final boolean cond2 = ((duration()+curTs-mTimestampOfLastWriteIndex)/1000 >= mLimitSeconds);
            final boolean cond3 = isTimeshift();
            final boolean cond4 = (mSegments.size()>1);
            if ((cond1 || cond2) && cond3 && cond4) {
                removeSegment(getFirstSegmentId());
            }
        }
        JDvrSegment currSegment = getLastSegment();
        // 3. Update index file if necessary
        final long newSize = size() + size;
        {
            final boolean cond1 = (currSegment.size() == 0);
            final long timeOffsetOfSegment = cond1 ? 0 : currSegment.duration()+mAccumulatedDuration;
            final long timeOffsetFromOrigin = currSegment.getStartTime()+timeOffsetOfSegment;
            final boolean cond2 = mPidHasChanged;
            if (cond1 || cond2) {
                final String streamStr = mCurrentRecordingStreams.stream().map(Object::toString).collect(Collectors.joining(","));
                final String line = String.format(Locale.US,
                        "{\"time\":%d, \"time_offset_from_origin\":%d, \"id\":%d, \"nb_pids\":%d, \"pids\":[%s]}\n",
                        timeOffsetOfSegment,timeOffsetFromOrigin,currSegment.id(),mCurrentRecordingStreams.size(),streamStr);
                currSegment.writeIndex(line.getBytes(),line.length());
                mPidHasChanged = false;
            }
            final boolean cond3 = (newSize <= mLimitSize);
            final boolean cond4 = (curTs - mTimestampOfLastWriteIndex >= mMinIndexInterval);
            if (cond1 || (cond3 && (is_iframe || cond4))) {
                final String line = String.format(Locale.US,"{\"time\":%d, \"offset\":%d, \"pts\":%d, \"iframe_size\":%d}\n",
                        timeOffsetOfSegment,currSegment.size(),pts,(is_iframe?size:0));
                currSegment.writeIndex(line.getBytes(), line.length());
                mTimestampOfLastWriteIndex = curTs;
                mAccumulatedDuration = 0;
                updateStatFile(false);
                updateListFile(false);
            }
        }
        // 4. Write data to TS file
        int ret = 0;
        {
            final boolean cond1 = (newSize <= mLimitSize);
            if (cond1) {
                ret = currSegment.write(buffer, offset, size);
            }
        }
        return ret;
    }
    public int read(byte[] buffer, int offset, int size, boolean for_psi) throws IOException {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        JDvrSegment seg = mSegments.stream().filter(s -> (s.id() == mSegmentIdBeingRead)).findFirst().orElse(null);
        if (seg == null) {
            return 0;
        }
        int n;
        n = seg.read(buffer,offset,size);
        if (n == -1) { // In case current segment has reached end
            final int nextSegmentId = mSegmentIdBeingRead + 1;
            seg = mSegments.stream().filter(s -> (s.id() == nextSegmentId)).findFirst().orElse(null);
            if (seg != null) {
                mSegmentIdBeingRead += 1;
                String line =  String.format(Locale.US,"reading segment transition in playback: %04d => %04d",
                        mSegmentIdBeingRead-1, mSegmentIdBeingRead);
                Log.d(TAG,line);
                seg.seek(0L);
                n = seg.read(buffer,offset,size);
                final int err = seg.error();
                if (err > 0) {
                    throw new IOException("JDvrSegment has error "+err);
                }
            } else {
                return -1;
            }
        }
        if (n>0 && !for_psi) {
            mOngoingIndexArray.addAll(seg.getNewlyReadIndexArray());
        }
        return n;
    }
    public boolean seek(int ms, boolean iframe_only) {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        JDvrSegment ref = new JDvrSegment("",-1, 2, 0);
        ref.setStartTime(ms);
        int i = Collections.binarySearch(mSegments,ref,mStartTimeCmp);
        if (i >= mSegments.size()) {
            Log.w(TAG,"seek: input ms "+ms+" is invalid");
            return false;
        } else if (i < 0) {
            i = -(i+2);
            if (i == -1) {
                i=0;
            }
        }
        JDvrSegment segment = mSegments.get(i);
        final long timeOffset = ms - segment.getStartTime();
        Log.d(TAG,"timeOffset("+timeOffset+") = ms("+ms+") - seg#"+segment.id()+".startTime("+segment.getStartTime()+")");
        if (timeOffset < 0) {
            Log.w(TAG,"seek: timeOffset "+timeOffset+" is invalid");
            return false;
        }
        final JDvrSegment.JDvrSegmentTimeOffsetIndex index = segment.getOffsetOf(timeOffset, iframe_only);
        if (index == null) {
            Log.w(TAG,"seek: cannot get valid index from timeOffset:"+timeOffset+", iframe_only:"+iframe_only);
            return false;
        } else if (index.offset < 0) {
            Log.w(TAG,"seek: offset "+index.offset+" is invalid");
            return false;
        }
        final int ms2 = (int)(segment.getStartTime() + index.time);
        mSegments.forEach(seg -> seg.seek(0));
        segment.seek(index.offset);
        mSegmentIdBeingRead = segment.id();
        Log.i(TAG,"JDvrFile.seek("+ms+","+iframe_only+"), revised ms:"+ms2+", seg#"+i+" + "+timeOffset+"ms)");
        mOngoingSeekArray.add(ms2);
        mOngoingIndexArray.clear();
        return true;
    }
    public JDvrSegment getFirstSegment() {
        return (mSegments.size() > 0) ? mSegments.get(0) : null;
    }
    public JDvrSegment getLastSegment() {
        return (mSegments.size() > 0) ? mSegments.get(mSegments.size()-1) : null;
    }
    public int getSegmentIdBeingRead() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        return mSegmentIdBeingRead;
    }
    /**
     * Get current playing time in ms from origin
     *
     * @return  playing time if operation is successful, or -1 if there is any problem.
     */
    public long getPlayingTime() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        final long seekPosition = getLastOngoingSeekPosition();   // in ms
        final long ptsPosition = (mOngoingIndexArray.size() > 0) ? mOngoingIndexArray.get(0).timeOffsetFromOrigin : -1L;
        return (seekPosition == -1 ? ptsPosition : seekPosition);
    }

    /**
     * The purpose of this function is for JDvrRecorder to notify any stream change to JDvrFile, so
     * that JDvrFile can reflect those changes in associated index file.
     * @param newStreamArray A list of streams that are being recorded.
     * @return true if it is aware of some differences and updates its own stream array based on
     * the input one, or false if it fails to find out any stream change.
     */
    public boolean updateRecordingStreams(ArrayList<JDvrStreamInfo> newStreamArray) {
        if (mType == 2) { throw new RuntimeException("Cannot do this under Playback situation"); }
        Comparator<JDvrStreamInfo> streamInfoCmp = Comparator.comparingInt(info -> info.pid);
        mCurrentRecordingStreams.sort(streamInfoCmp);
        newStreamArray.sort(streamInfoCmp);
        if (mCurrentRecordingStreams.equals(newStreamArray)) {
            return false;
        }
        mCurrentRecordingStreams = newStreamArray.stream().distinct().collect(Collectors.toCollection(ArrayList::new));
        mPidHasChanged = true;
        return true;
    }
    public int getIFrameSizeAt(int ms) {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        JDvrSegment ref = new JDvrSegment("",-1, 2, 0);
        ref.setStartTime(ms);
        int i = Collections.binarySearch(mSegments,ref,mStartTimeCmp);
        if (i >= mSegments.size()) {
            Log.w(TAG,"seek: input ms "+ms+" is invalid");
            return 0;
        } else if (i < 0) {
            i = -(i+2);
            if (i == -1) {
                i=0;
            }
        }
        JDvrSegment segment = mSegments.get(i);
        final long timeOffset = ms - segment.getStartTime();
        if (timeOffset < 0) {
            Log.w(TAG,"seek: timeOffset "+timeOffset+" is invalid");
            return 0;
        }
        return segment.getIFrameSizeOf(timeOffset);
    }
    private boolean updateStatFile(boolean sync_mode) throws IOException {
        loadStatHeader();
        final long total_size = size();
        final String drmPart = mEncrypted ? ((mEncMode == 1) ? String.format(Locale.US,", \"encrypted\":true, \"enc_mode\":%d, \"block_size\":%d",mEncMode,mBlockSize)
                : String.format(Locale.US,", \"encrypted\":true, \"enc_mode\":%d",mEncMode)) : "";
        final String statLine = String.format(Locale.US,
                "{\"size\":%d, \"duration\":%d, \"packets\":%d, \"first_segment_id\":%d, \"last_segment_id\":%d, \"limit_size\":%d, \"limit_duration\":%d%s}\n",
                total_size,duration(),total_size/188, getFirstSegmentId(), getLastSegmentId(),
                (mLimitSize == Long.MAX_VALUE ? 0 : Math.abs(mLimitSize)),
                (mLimitSeconds == Integer.MAX_VALUE ? 0 : Math.abs(mLimitSeconds)),
                drmPart);
        final byte[] statBytes = statLine.getBytes(StandardCharsets.UTF_8);
        boolean headerChanged = false;
        if (mCurrCASMetaData.length() > 0) {
            final String latestCASMetaDataLine = buildCASMetaDataLine(mCurrCASMetaData);
            mCurrCASMetaData = "";
            if (latestCASMetaDataLine.length() > 0) {
                final int existingLine = mRecentCASMetaDataLines.indexOf(latestCASMetaDataLine) + 1;
                if (existingLine > 0) {
                    Log.d(TAG, "Ignore duplicated CAS metadata, line:" + existingLine + ", total metadata lines:" + mRecentCASMetaDataLines.size() + ", mCASAreaEndOffset:" + mCASAreaEndOffset);
                } else {
                    mRecentCASMetaDataLines.add(0, latestCASMetaDataLine);
                    while (mRecentCASMetaDataLines.size() > 3) {
                        mRecentCASMetaDataLines.remove(mRecentCASMetaDataLines.size() - 1);
                    }
                    updateCASMetaDataLineLengths();
                    Log.d(TAG, "Added CAS metadata to stat file, line:1, total metadata lines:" + mRecentCASMetaDataLines.size() + ", mCASAreaEndOffset:" + mCASAreaEndOffset);
                    headerChanged = true;
                }
            }
        }
        try (RandomAccessFile statStream = new RandomAccessFile(mStatPath, sync_mode ? "rws" : "rw")) {
            if (headerChanged) {
                final StringBuilder headerBuilder = new StringBuilder();
                mRecentCASMetaDataLines.forEach(headerBuilder::append);
                final byte[] headerBytes = headerBuilder.toString().getBytes(StandardCharsets.UTF_8);
                statStream.setLength(0);
                statStream.write(headerBytes, 0, headerBytes.length);
                statStream.write(statBytes, 0, statBytes.length);
                statStream.setLength(headerBytes.length + statBytes.length);
            } else {
                statStream.seek(mCASAreaEndOffset);
                statStream.write(statBytes, 0, statBytes.length);
                statStream.setLength(mCASAreaEndOffset + statBytes.length);
            }
        }
        return true;
    }
    public boolean updateListFile(boolean sync_mode) throws IOException {
        if (mType == 2) { throw new RuntimeException("Cannot do this under Playback situation"); }
        final int len = mSegments.size();
        if (len > 0) {
            mListContentFromRecorder = mFixedListContent + mSegments.get(len-1).toString();
            try (RandomAccessFile listStream = new RandomAccessFile(mListPath, sync_mode ? "rws" : "rw")) {
                listStream.write(mListContentFromRecorder.getBytes(), 0, mListContentFromRecorder.length());
                listStream.setLength(mListContentFromRecorder.length());
            }
        }
        return true;
    }
    public static boolean isEffectiveLimitSize(long size) {
        return (size > 0L && size != Long.MAX_VALUE);
    }
    public static boolean isEffectiveLimitDuration(long duration) {
        return (duration > 0L && duration != Integer.MAX_VALUE);
    }
    public void updateLastPts(long pts) {
        final int size = mOngoingIndexArray.size();
        for (int i=0; i<size; i++) {
            final long pts0 = mOngoingIndexArray.get(i).pts;
            final long pts1 = mOngoingIndexArray.get(i).pts+mOngoingIndexArray.get(i).pts_length;
            final long playingTime = mOngoingIndexArray.get(i).timeOffsetFromOrigin;
            final int size2 = mOngoingSeekArray.size();
            if (size2 > 0) {
                for (int j = size2-1; j >= 0; j--) {
                    final int diff = (int) playingTime/1000 - mOngoingSeekArray.get(j)/1000;    // in sec
                    if (diff >= 0 && diff <= 2) {
                        mOngoingSeekArray.subList(0,j+1).clear();
                        break;
                    }
                }
            }
            if (pts >= pts0 && pts <= pts1 && i>0) {
                mOngoingIndexArray.subList(0,i).clear();
                break;
            }
        }
    }
    public ArrayList<JDvrStreamInfo> getStreamsInfoAt(long time) {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        final int segIdx = segmentsIndexOf(time);
        if (segIdx == -1) {
            Log.e(TAG,"Cannot get segment for time "+time);
            return null;
        }
        final JDvrSegment currSeg = mSegments.get(segIdx);
        final long segmentTimeOffset = time - currSeg.getStartTime();
        return currSeg.findMatchingStreamsInfo(segmentTimeOffset);
    }
    public void dumpSegments() {
        if (mSegments.size()>0) {
            Log.d(TAG, "segments size:"+mSegments.size()+", dump:"+mSegments.stream().map(JDvrSegment::toString).collect(Collectors.joining("/")));
        } else {
            Log.d(TAG, "segments size:0");
        }
    }
    public void updateCASMetaData(String message) {
        Log.d(TAG,"updateCASMetaData msg len:"+message.length());
        if (message.length() > 0) {
            mCurrCASMetaData = message;
            if (mType == 2) { // Update the stat file immediately in the case of playback
                try {
                    updateStatFile(false);
                } catch (IOException e) {
                    Log.e(TAG, "Exception at " + JDvrCommon.getCallerInfo(3) + ": " + e);
                }
            }
        }
    }
    public String getGlobalCASMetaData() {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        try (BufferedReader reader = Files.newBufferedReader(Paths.get(mStatPath), StandardCharsets.UTF_8)) {
            for (int i = 0; i < 3; i++) {
                final String line = reader.readLine();
                final boolean valid = isValidCASMetaDataLine(line);
                Log.d(TAG, "getGlobalCASMetaData line:" + (i + 1) + ", valid:" + valid + ", content:" + String.valueOf(line));
                if (valid) {
                    final String metadata = extractCASMetaDataFromLine(line);
                    if (metadata != null) {
                        return metadata;
                    }
                }
            }
        } catch (IOException e) {
            Log.e(TAG, "Exception at " + JDvrCommon.getCallerInfo(3) + ": " + e);
        }
        return null;
    }
    public String getCASMetaDataOf(long timeOffsetFromOrigin) {
        if (mType < 2) { throw new RuntimeException("Cannot do this under Recording situation"); }
        final int segIdx = segmentsIndexOf(timeOffsetFromOrigin);
        if (segIdx == -1) {
            Log.e(TAG,"Cannot get segment for time "+timeOffsetFromOrigin);
            return null;
        }
        final JDvrSegment currSeg = mSegments.get(segIdx);
        final long segTimeOffset = Math.max(timeOffsetFromOrigin-currSeg.getStartTime(),0);
        String metadata = currSeg.getCASMetaDataOf(segTimeOffset);
        if (metadata != null) {
            return metadata;
        }
        metadata = currSeg.getInitialCASMetaData();
        return metadata;
    }
    public int getLastOngoingSeekPosition() {
        final int n = mOngoingSeekArray.size();
        return (n>0 ? mOngoingSeekArray.get(n-1) : -1);
    }

    // Private functions
    private void loadStatHeader() throws IOException {
        if (mStatHeaderLoaded) {
            return;
        }
        mRecentCASMetaDataLines.clear();
        Arrays.fill(mCASMetaDataLineLengths, 0);
        mCASAreaEndOffset = 0;
        final File statFile = new File(mStatPath);
        if (!statFile.exists() || statFile.length() == 0) {
            mStatHeaderLoaded = true;
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(Paths.get(mStatPath), StandardCharsets.UTF_8)) {
            for (int i = 0; i < 3; i++) {
                final String line = reader.readLine();
                if (!isCASMetaDataLine(line)) {
                    break;
                }
                mRecentCASMetaDataLines.add(line + "\n");
            }
        }
        updateCASMetaDataLineLengths();
        mStatHeaderLoaded = true;
    }
    private void updateCASMetaDataLineLengths() {
        Arrays.fill(mCASMetaDataLineLengths, 0);
        mCASAreaEndOffset = 0;
        for (int i = 0; i < mRecentCASMetaDataLines.size() && i < mCASMetaDataLineLengths.length; i++) {
            mCASMetaDataLineLengths[i] = mRecentCASMetaDataLines.get(i).getBytes(StandardCharsets.UTF_8).length;
            mCASAreaEndOffset += mCASMetaDataLineLengths[i];
        }
    }
    private boolean isCASMetaDataLine(String line) {
        return line != null && line.startsWith("{\"cas_metadata\":");
    }
    private boolean isValidCASMetaDataLine(String line) {
        if (line == null || line.length() == 0) {
            return false;
        }
        boolean hasCASMetaData = false;
        try {
            JsonReader reader = new JsonReader(new StringReader(line));
            reader.beginObject();
            while (reader.hasNext()) {
                final String name = reader.nextName();
                if ("cas_metadata".equals(name)) {
                    hasCASMetaData = true;
                }
                reader.skipValue();
            }
            reader.endObject();
            return hasCASMetaData;
        } catch (IOException | IllegalStateException e) {
            return false;
        }
    }
    private String extractCASMetaDataFromLine(String line) {
        if (line == null || line.length() == 0) {
            return null;
        }
        try {
            JsonReader reader = new JsonReader(new StringReader(line));
            reader.beginObject();
            while (reader.hasNext()) {
                final String name = reader.nextName();
                if ("cas_metadata".equals(name)) {
                    final String value = reader.nextString();
                    reader.endObject();
                    return value;
                }
                reader.skipValue();
            }
            reader.endObject();
        } catch (IOException | IllegalStateException e) {
            Log.e(TAG, "Failed to parse cas_metadata from stat line: " + e);
        }
        return null;
    }
    private String buildCASMetaDataLine(String metadata) {
        if (metadata == null || metadata.length() == 0) {
            return "";
        }
        return String.format(Locale.US, "{\"cas_metadata\":\"%s\"}\n", metadata);
    }
    private static int removeAssociatedFiles(String pathPrefix) {
        Log.d(TAG,"Removing files "+pathPrefix+"*");
        String[] lines;
        try {
            lines = Files.readAllLines(Paths.get(pathPrefix + ".list")).toArray(new String[0]);
        } catch (IOException e) {
            Log.w(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
            Log.w(TAG,"Removing files "+pathPrefix+" fails");
            return -1;
        }
        ExecutorService executor = Executors.newFixedThreadPool(10);
        Arrays.stream(lines).filter(line -> line.length()>0).forEach(line -> {
            executor.execute(() -> {
                final int segId = Integer.parseInt(line.split(",")[0]);
                final String segPrefix = String.format(Locale.US,"%s-%04d",pathPrefix,segId);
                Log.d(TAG,"removing "+segPrefix+".ts/.idx");
                File idxFile = new File(segPrefix + ".idx");
                if (idxFile.isFile()) {
                    idxFile.delete();
                }
                File tsFile = new File(segPrefix + ".ts");
                if (tsFile.isFile()) {
                    tsFile.delete();
                }
                Log.d(TAG,"removing "+segPrefix+".ts/.idx done");
            });
        });
        executor.execute(() -> {
            File statFile = new File(pathPrefix + ".stat");
            if (statFile.isFile()) {
                Log.d(TAG, "removing "+statFile.getAbsolutePath());
                statFile.delete();
                Log.d(TAG, "removing "+statFile.getAbsolutePath()+" done");
            }
            File listFile = new File(pathPrefix+".list");
            if (listFile.isFile()) {
                Log.d(TAG,"removing "+listFile.getAbsolutePath());
                listFile.delete();
                Log.d(TAG, "removing "+listFile.getAbsolutePath()+" done");
            }
        });
        executor.shutdown();
        while (!executor.isTerminated()) {
            // Wait for all threads to finish
        }
        Log.d(TAG,"Removing files "+pathPrefix+"* done");
        return 0;
    }
    private static boolean createLockIfNotExist(String path) {
        File lockFile = new File(path);
        if (!lockFile.exists()) {
            try {
                lockFile.createNewFile();
            } catch (IOException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                e.printStackTrace();
                return false;
            }
        }
        return true;
    }
    private void commonProcedure(boolean trunc) {
        if (!createLockIfNotExist(mLockPath)) {
            throw new RuntimeException("Cannot create .lock file");
        }
        try {
            mLockChannel = new RandomAccessFile(mLockPath, "rw").getChannel();
            Log.d(TAG,"lock(0-100) for recording");
            mLock = mLockChannel.tryLock(0, 100, false);
            if (mLock == null) {
                throw new RuntimeException("Cannot acquire lock for recording");
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
    private int segmentsIndexOf(long timeOffset) {
        if (timeOffset < 0) {
            return -1;
        }
        return IntStream.range(0,mSegments.size()).filter(i->mSegments.get(i).getStartTime()+mSegments.get(i).duration()>=timeOffset).findFirst().orElse(-1);
    }
    private static JDvrStatFileInfo parseStatFile(String path) {
        JDvrStatFileInfo info = new JDvrStatFileInfo();
        try {
            final String[] lines = Files.readAllLines(Paths.get(path)).toArray(new String[0]);
            if (lines.length == 0) {
                return null;
            }
            final String statLine = Arrays.stream(lines)
                    .filter(line -> line.contains("\"size\"") && line.contains("\"duration\""))
                    .findFirst().orElse(null);
            if (statLine == null) {
                return null;
            }
            JsonReader reader = new JsonReader(new StringReader(statLine));
            info.limit_size = Long.MAX_VALUE;
            info.limit_duration = Integer.MAX_VALUE;
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                switch (name) {
                    case "limit_size":
                        info.limit_size = reader.nextLong();
                        break;
                    case "limit_duration":
                        info.limit_duration = reader.nextInt();
                        break;
                    case "size":
                        info.size = reader.nextLong();
                        break;
                    case "duration":
                        info.duration = reader.nextLong();
                        break;
                    case "packets":
                        info.packets = reader.nextLong();
                        break;
                    case "first_segment_id":
                        info.first_segment_id = reader.nextInt();
                        break;
                    case "last_segment_id":
                        info.last_segment_id = reader.nextInt();
                        break;
                    case "encrypted":
                        info.encrypted = reader.nextBoolean();
                        break;
                    case "enc_mode":
                        info.enc_mode = reader.nextInt();
                        break;
                    case "block_size":
                        info.block_size = reader.nextInt();
                        break;
                    default:
                        reader.skipValue();
                        break;
                }
            }
            reader.endObject();
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            return null;
        }
        return info;
    }
    private static boolean repairFiles(String pathPrefix) {
        Log.d(TAG,"Repairing "+pathPrefix);
        final String dirName = pathPrefix.substring(0,pathPrefix.lastIndexOf('/'));
        File dir = new File(dirName);
        if (!dir.exists()) {
            Log.w(TAG,"Cannot repair recording, for "+dir.getAbsolutePath()+" doesn't exist.");
            return false;
        }
        final File[] files = dir.listFiles(file -> (file.getAbsolutePath().matches(pathPrefix+"-\\d+\\.idx") && file.isFile() && file.length()>0));
        if (files == null || files.length == 0) {
            Log.w(TAG,"Cannot repair recording "+pathPrefix+", for there is not any associated .idx files");
            return false;
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        Integer[] segIds = Arrays.stream(files).map(File::toPath).map(Path::toString)
                .map(s -> Integer.parseInt(s.substring(s.lastIndexOf('-')+1,s.lastIndexOf('.'))))
                .toArray(Integer[]::new);
        ArrayList<JDvrSegment> segments = new ArrayList<>();
        for (Integer id : segIds) {
            JDvrSegment seg = new JDvrSegment(pathPrefix, id,1,2);
            segments.add(seg);
        }
        final long size = segments.stream().mapToLong(JDvrSegment::size).sum();
        final long duration = segments.stream().mapToLong(JDvrSegment::duration).sum();
        final int first_seg_id = segments.get(0).id();
        final int last_seg_id = segments.get(segments.size()-1).id();
        final String statContent = String.format(Locale.US,"{\"size\":%d, \"duration\":%d, "
                +"\"packets\":%d, \"first_segment_id\":%d, \"last_segment_id\":%d, "
                +"\"limit_size\":0, \"limit_duration\":0}",
                size,duration,size/188,first_seg_id,last_seg_id);
        //Log.d(TAG,"Repaired statContent:"+statContent);
        final String listContent = segments.stream().map(JDvrSegment::toString).collect(Collectors.joining());
        //Log.d(TAG,"Repaired listContent:"+listContent);
        try (RandomAccessFile statStream = new RandomAccessFile(pathPrefix+".stat", "rws")) {
            statStream.setLength(0);
            statStream.write(statContent.getBytes(), 0, statContent.length());
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            return false;
        }
        try (RandomAccessFile listStream = new RandomAccessFile(pathPrefix+".list", "rws")) {
            listStream.setLength(0);
            listStream.write(listContent.getBytes(), 0, listContent.length());
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            return false;
        }
        Log.d(TAG,"Repaired "+pathPrefix);
        return true;
    }
    private boolean checkListContent(final String content) {
        return mListContentPattern.matcher(content).matches();
    }
}
