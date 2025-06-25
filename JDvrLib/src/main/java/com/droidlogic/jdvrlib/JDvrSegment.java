package com.droidlogic.jdvrlib;

import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.JsonReader;
import android.util.Log;

import com.droidlogic.jdvrlib.JDvrCommon.*;
import com.droidlogic.jdvrlib.JDvrRecorder.JDvrStreamInfo;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

class JDvrSegment {
    final private String TAG = JDvrSegment.class.getSimpleName();
    final private String mPathPrefix;
    final private int mMode;  // 0: for recording, 1: for playback, 2: for comparator
    final private int mSegmentID;
    final private String mTsPath;
    private File mTsFile = null;
    private RandomAccessFile mTsStream = null;  // for recording
    private AsynchronousFileChannel mAsyncFileChannel = null;   // for playback
    final private String mIndexPath;
    private File mIndexFile = null;
    private RandomAccessFile mIndexStream = null;
    private long mLastReadOffset = 0L;  // for playback only
    private static int mMaxSegmentSize = 100*1024*1024;
    private static int mMaxSegmentDuration = 60;
    private long mFirstWriteTimestamp = 0;  // for recording only
    private long mLastWriteTimestamp = 0;   // for recording only
    private long mDuration = 0L;    // in ms
    private long mStartTime = 0L;   // in ms
    private int mLoadLevel = 0;     // mainly for playback
    final private static String regex1 = ".*\"offset\":.*";
    final private static String regex2 = ".*nb_pids.*";
    private int mProcessedLines = 0;
    private boolean mLastSegment = false;
    private int mErrorFlag = 0x0;   // 0x1 for FileNotFoundException
    private final ArrayList<JDvrSegmentTimeOffsetIndex> mTimeOffsetIndexArray = new ArrayList<>();
    private final Comparator<JDvrSegmentTimeOffsetIndex> mIndexTimeCmp = Comparator.comparingLong(idx -> idx.time);
    private final Comparator<JDvrSegmentTimeOffsetIndex> mIndexOffsetCmp = Comparator.comparingLong(idx -> idx.offset);
    private final ArrayList<JDvrSegmentTimeStreamIndex> mTimeStreamIndexArray = new ArrayList<>();
    private final ArrayList<JDvrNewlyReadIndex> mNewlyReadIndexArray = new ArrayList<>();

    public static class JDvrNewlyReadIndex {
        int segment_id;
        int index;
        long time;                  // in ms
        long timeOffsetFromOrigin;  // in ms
        long pts;               // in 90KHz
        long pts_length;        // in 90KHz
        public JDvrNewlyReadIndex() {
            this.segment_id = -1;
            this.index = -1;
            this.time = 0;
            this.timeOffsetFromOrigin = 0;
            this.pts = 0;
            this.pts_length = 0;
        }
        public String toString() {
            return "{seg#"+segment_id+", idx:"+index+", seg_time:"+time+", abs_time:"+timeOffsetFromOrigin+", pts:"+pts+", pts_length:"+pts_length+"}";
        }
    }
    public static class JDvrSegmentTimeOffsetIndex {
        long time;
        long offset;
        long pts;
        int iframe_size;
        String cas_metadata;

        public JDvrSegmentTimeOffsetIndex(long time, long offset, long pts) {
            this.time = time;
            this.offset = offset;
            this.pts = pts;
            this.iframe_size = 0;
            this.cas_metadata = null;
        }
        public JDvrSegmentTimeOffsetIndex(long time, long offset, long pts, int iframe_size, String cas_metadata) {
            this.time = time;
            this.offset = offset;
            this.pts = pts;
            this.iframe_size = iframe_size;
            this.cas_metadata = cas_metadata;
        }
    }
    private static class JDvrSegmentTimeStreamIndex {
        long time;
        long timeOffsetFromOrigin;
        int id;
        ArrayList<JDvrStreamInfo> pids;
        String cas_metadata;

        public JDvrSegmentTimeStreamIndex(long time, long timeOffsetFromOrigin, int id, ArrayList<JDvrStreamInfo> pids, String cas_metadata) {
            this.time = time;
            this.timeOffsetFromOrigin = timeOffsetFromOrigin;
            this.id = id;
            this.pids = pids;
            this.cas_metadata = cas_metadata;
        }
    }

    @Override
    public String toString() {
        return String.format(Locale.US, "%d,%d,%d\n", mSegmentID, mStartTime, mDuration);
    }

    public JDvrSegment(String path_prefix, int segment_id, int mode, int level) {
        mSegmentID = segment_id;
        mMode = mode;
        if (mMode == 2) {
            mPathPrefix = "";
            mTsPath = "";
            mIndexPath = "";
        } else {
            mPathPrefix = String.format(Locale.US, "%s-%04d", path_prefix, mSegmentID);
            mTsPath = String.format(Locale.US, "%s.ts", mPathPrefix);
            mIndexPath = String.format(Locale.US, "%s.idx", mPathPrefix);
            load(level);
        }
    }

    public int id() {
        return mSegmentID;
    }
    public int getVideoPid() {
        if (mLoadLevel < 3) {
            load(3);
        }
        if (mTimeStreamIndexArray.size() == 0) {
            return 0x1fff;
        }
        JDvrStreamInfo info = mTimeStreamIndexArray.get(0).pids.stream()
                .filter(i -> (i.type == JDvrStreamType.STREAM_TYPE_VIDEO))
                .findFirst().orElse(null);
        return (info!=null) ? info.pid : 0x1fff;
    }
    public String getVideoMIMEType() {
        if (mLoadLevel < 3) {
            load(3);
        }
        if (mTimeStreamIndexArray.size() == 0) {
            return null;
        }
        JDvrStreamInfo info = mTimeStreamIndexArray.get(0).pids.stream()
                .filter(i -> (i.type == JDvrStreamType.STREAM_TYPE_VIDEO))
                .findFirst().orElse(null);
        if (info == null) {
            return null;
        } else if (info.format == JDvrVideoFormat.VIDEO_FORMAT_MPEG2) {
            return MediaFormat.MIMETYPE_VIDEO_MPEG2;
        } else if (info.format == JDvrVideoFormat.VIDEO_FORMAT_H264) {
            return MediaFormat.MIMETYPE_VIDEO_AVC;
        } else if (info.format == JDvrVideoFormat.VIDEO_FORMAT_HEVC) {
            return MediaFormat.MIMETYPE_VIDEO_HEVC;
        }
        return null;
    }
    public int getVideoFormat() {
        if (mLoadLevel < 3) {
            load(3);
        }
        if (mTimeStreamIndexArray.size() == 0) {
            return JDvrVideoFormat.VIDEO_FORMAT_UNDEFINED;
        }
        JDvrStreamInfo info = mTimeStreamIndexArray.get(0).pids.stream()
                .filter(i -> (i.type == JDvrStreamType.STREAM_TYPE_VIDEO))
                .findFirst().orElse(null);
        return (info != null) ? info.format : JDvrVideoFormat.VIDEO_FORMAT_UNDEFINED;
    }
    public int getAudioPID() {
        if (mLoadLevel < 3) {
            load(3);
        }
        if (mTimeStreamIndexArray.size() == 0) {
            return 0x1fff;
        }
        JDvrStreamInfo info = mTimeStreamIndexArray.get(0).pids.stream()
                .filter(i -> (i.type == JDvrStreamType.STREAM_TYPE_AUDIO))
                .findFirst().orElse(null);
        return (info!=null) ? info.pid : 0x1fff;
    }
    public String getAudioMIMEType() {
        if (mLoadLevel < 3) {
            load(3);
        }
        if (mTimeStreamIndexArray.size() == 0) {
            return null;
        }
        JDvrStreamInfo info = mTimeStreamIndexArray.get(0).pids.stream()
                .filter(i -> (i.type == JDvrStreamType.STREAM_TYPE_AUDIO))
                .findFirst().orElse(null);
        if (info == null) {
            return null;
        }
        return JDvrCommon.JDvrAudioFormatToMimeType(info.format);
    }
    public int getAudioFormat() {
        if (mLoadLevel < 3) {
            load(3);
        }
        if (mTimeStreamIndexArray.size() == 0) {
            return JDvrAudioFormat.AUDIO_FORMAT_UNDEFINED;
        }
        JDvrStreamInfo info = mTimeStreamIndexArray.get(0).pids.stream()
                .filter(i -> (i.type == JDvrStreamType.STREAM_TYPE_AUDIO))
                .findFirst().orElse(null);
        return (info != null) ? info.format : JDvrAudioFormat.AUDIO_FORMAT_UNDEFINED;
    }
    private int load(int level) {
        //final long ts1 = SystemClock.elapsedRealtime();
        if (level <= 0 || level > 4) {
            return 0;
        }
        try {
            Path path = Paths.get(mIndexPath);
            if (level == 1 && mLoadLevel < 1) {
                mLoadLevel = (mDuration > 0) ? 1 : 0;
            }
            if (level > 1 && mLoadLevel < 2) {
                if (mTsFile == null) {
                    mTsFile = new File(mTsPath);
                }
                if (mTsStream == null) {
                    if (mMode == 0) {
                        mTsStream = new RandomAccessFile(mTsFile, "rw");
                        mTsStream.setLength(0);
                    } else {
                        mAsyncFileChannel = AsynchronousFileChannel.open(Paths.get(mTsPath), StandardOpenOption.READ);
                    }
                }
                if (mIndexFile == null) {
                    mIndexFile = new File(mIndexPath);
                }
                if (mIndexStream == null) {
                    mIndexStream = new RandomAccessFile(mIndexFile, ((mMode == 0) ? "rw" : "r"));
                    if (mMode == 0) {
                        mIndexStream.setLength(0);
                    } else if (mMode == 1) {
                        if (mIndexStream.length() == 0 && id() == 0) {
                            throw new FileNotFoundException("First segment's index is invalid");
                        }
                    }
                }
                if (!mTsFile.exists() || !mIndexFile.exists()) {
                    Log.w(TAG, "Trying to load segment " + mPathPrefix + ", but files don't exist");
                } else {
                    mLoadLevel = 2;
                }
            }
            if (level == 3) {
                final String[] lines = Files.readAllLines(path).toArray(new String[0]);
                if (lines.length > 0) {
                    boolean cond1 = false;
                    boolean cond2 = false;
                    String indexInfo = IntStream.rangeClosed(1, lines.length)
                            .mapToObj(i -> lines[lines.length - i])
                            .filter(s -> s.matches(regex1)).findFirst().orElse(null);
                    if (indexInfo != null) {
                        JDvrSegmentTimeOffsetIndex idx1 = parseTimeOffsetIndex(indexInfo);
                        if (idx1 != null) {
                            final long tsFileLen = mTsFile.length();
                            mDuration = (idx1.offset > tsFileLen ? getTimeOffsetOf(tsFileLen) : idx1.time);
                            cond1 = true;
                        }
                    }
                    String streamInfo = Arrays.stream(lines).filter(s -> s.matches(regex2))
                            .findFirst().orElse(null);
                    if (streamInfo != null) {
                        JDvrSegmentTimeStreamIndex idx2 = parseTimeStreamIndex(streamInfo);
                        if (idx2 != null) {
                            mTimeStreamIndexArray.clear();
                            mTimeStreamIndexArray.add(idx2);
                            mStartTime = idx2.timeOffsetFromOrigin - idx2.time;
                            cond2 = true;
                        }
                    }
                    if (cond1 && cond2) {
                        mLoadLevel = 3;
                    }
                }
            } else if (level == 4) {
                final String[] lines = Files.readAllLines(path).toArray(new String[0]);
                if (lines.length > 0) {
                    Arrays.stream(lines).skip(mProcessedLines).filter(s -> s.matches(regex1))
                            .forEach(line -> mTimeOffsetIndexArray.add(parseTimeOffsetIndex(line)));
                    mTimeOffsetIndexArray.removeIf(Objects::isNull);
                    if (mProcessedLines == 0) {
                       mTimeStreamIndexArray.clear();
                    }
                    Arrays.stream(lines).skip(mProcessedLines).filter(s -> s.matches(regex2))
                            .forEach(line -> mTimeStreamIndexArray.add(parseTimeStreamIndex(line)));
                    mTimeStreamIndexArray.removeIf(Objects::isNull);
                    JDvrSegmentTimeOffsetIndex idx1 = null;
                    if (mTimeOffsetIndexArray.size() > 0) {
                        idx1 = mTimeOffsetIndexArray.get(mTimeOffsetIndexArray.size() - 1);
                        mDuration = idx1.time;
                    }
                    JDvrSegmentTimeStreamIndex idx2 = null;
                    if (mTimeStreamIndexArray.size() > 0) {
                        idx2 = mTimeStreamIndexArray.get(mTimeStreamIndexArray.size() - 1);
                        mStartTime = idx2.timeOffsetFromOrigin - idx2.time;
                    }
                    if (idx1 != null && idx2 != null) {
                        mLoadLevel = 4;
                    }
                }
                mProcessedLines = lines.length;
            }
        } catch (FileNotFoundException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            mErrorFlag |= 0x1;
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
        //} finally {
            //final long ts2 = SystemClock.elapsedRealtime();
            //Log.i(TAG, String.format("load(%d) segment %s, time spent: %dms", level, mPathPrefix, ts2 - ts1));
        }
        return mLoadLevel;
    }
    public int write(byte[] buffer, int offset, int size) throws IOException {
        if (mMode == 1) { throw new RuntimeException("Cannot do this under Playback situation"); }
        if (mLoadLevel < 2) {
            load(2);
        }
        mTsStream.seek(mTsStream.length());
        mTsStream.write(buffer, offset, size);
        if (mFirstWriteTimestamp == 0) {
            mFirstWriteTimestamp = SystemClock.elapsedRealtime();
        }
        mLastWriteTimestamp = SystemClock.elapsedRealtime();
        return size;
    }
    public int writeIndex(byte[] buffer, int size) throws IOException {
        if (mMode == 1) { throw new RuntimeException("Cannot do this under Playback situation"); }
        if (mLoadLevel < 2) {
            load(2);
        }
        JsonReader reader = new JsonReader(new StringReader(new String(buffer)));
        long timeOffset = -1;
        long timeOffsetFromOrigin = -1;
        long offset = -1;
        int iframe_size = 0;
        String cas_metadata = null;
        try {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                switch (name) {
                    case "time":
                        timeOffset = reader.nextLong();
                        break;
                    case "time_offset_from_origin":
                        timeOffsetFromOrigin = reader.nextLong();
                        break;
                    case "offset":
                        offset = reader.nextLong();
                        break;
                    case "iframe_size":
                        iframe_size = reader.nextInt();
                        break;
                    case "cas_metadata":
                        cas_metadata = reader.nextString();
                        break;
                    default:
                        reader.skipValue();
                        break;
                }
            }
            reader.endObject();
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
        }
        if (timeOffset >= 0) {
            mDuration = timeOffset;
            if (offset >= 0) {
                mTimeOffsetIndexArray.add(new JDvrSegmentTimeOffsetIndex(timeOffset,offset,0L,iframe_size,cas_metadata));
            }
        }
        if (timeOffsetFromOrigin > 0 && mStartTime == 0) {
            mStartTime = timeOffsetFromOrigin - timeOffset;
        }
        mIndexStream.seek(mIndexStream.length());
        Log.d(TAG,"writing index: "+new String(buffer));
        mIndexStream.write(buffer, 0, size);
        return 0;
    }
    public int read(byte[] buffer, int offset, int size) throws IOException {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        if (mLoadLevel < 2) {
            load(2);
        }
        if (size%188 != 0 || size == 0) {
            Log.w(TAG,"trying to read "+size+" bytes data which is 0 or NOT 188 aligned, so returning here");
            return 0;
        }
        ByteBuffer byteBuf = ByteBuffer.allocate(size);
        final long start = SystemClock.elapsedRealtime();
        Future<Integer> operation = mAsyncFileChannel.read(byteBuf,mLastReadOffset);
        boolean diskChecked = false;
        while (!operation.isDone()) {
            final long cur = SystemClock.elapsedRealtime();
            final long diff = cur - start;
            if (diff>100 && !diskChecked) {
                Log.w(TAG,"JDvrSegment.read took too much time: "+diff+" ms. Check if disk is still available.");
                File test = new File(mTsPath+".test");
                if (test.createNewFile()) {
                    test.delete();
                }
                diskChecked = true;
            }
            try {
                Thread.sleep(3);    // for avoiding busy loop
            } catch (InterruptedException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            }
        }
        int bytesRead = 0;
        try {
            bytesRead = operation.get();
        } catch (InterruptedException | ExecutionException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
        }
        if (bytesRead == -1) {
            return -1;
        }
        final int ret = bytesRead/188*188;
        byteBuf.flip();
        byteBuf.get(buffer,offset,ret);
        if (ret>0) {
            Integer i1 = findMatchingIndexByOffset(mLastReadOffset);
            Integer i2 = findMatchingIndexByOffset(mLastReadOffset+ret);
            if (i1 != null) {
                if (i2 == null) {
                    i2 = i1;
                }
                mNewlyReadIndexArray.clear();
                for (int i=i1; i<=i2; i++) {
                    JDvrNewlyReadIndex idx = new JDvrNewlyReadIndex();
                    idx.segment_id = id();
                    idx.index = i;
                    idx.time = mTimeOffsetIndexArray.get(i).time;
                    idx.timeOffsetFromOrigin = getStartTime() + idx.time;
                    idx.pts = mTimeOffsetIndexArray.get(i).pts;
                    if (i+1<mTimeOffsetIndexArray.size()) {
                        final long diff = mTimeOffsetIndexArray.get(i+1).pts - idx.pts;
                        idx.pts_length = (diff>0 ? diff : (mTimeOffsetIndexArray.get(i+1).time-mTimeOffsetIndexArray.get(i).time)*90);
                    } else {
                        idx.pts_length = JDvrFile.mMinIndexInterval*90;
                    }
                    mNewlyReadIndexArray.add(idx);
                }
            }
        }
        mLastReadOffset += ret;
        return ret;
    }
    public void seek(long pos) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        if (pos == mLastReadOffset || pos < 0) {
            return;
        }
        if (mLoadLevel < 2) {
            load(2);
        }
        try {
            mLastReadOffset = Math.min(pos, mAsyncFileChannel.size());
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
        }
    }
    public void close() {
        if (mLoadLevel < 2) {
            return;
        }
        try {
            Log.d(TAG,"closing seg#"+id());
            if (mTsStream != null) {
                mTsStream.close();
                mTsStream = null;
            }
            if (mAsyncFileChannel != null) {
                mAsyncFileChannel.close();
                mAsyncFileChannel = null;
            }
            if (mIndexStream != null) {
                mIndexStream.close();
                mIndexStream = null;
            }
        } catch (IOException | NullPointerException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
        }
    }
    public void delete() {
        Log.i(TAG,"Deleting segment: " + mTsPath);
        if (mLoadLevel < 2) {
            load(2);
        }
        mTsFile.delete();
        mIndexFile.delete();
        mTimeOffsetIndexArray.clear();
    }
    public int size() {
        if (mLoadLevel < 2) {
            load(2);
        }
        return (int)mTsFile.length();
    }
    static public void setMaxSegmentSize(int size) {
        mMaxSegmentSize = size;
    }
    static public void setMaxSegmentDuration(int duration) {
        mMaxSegmentDuration = duration;
    }
    static public int getMaxSegmentSize() {
        return mMaxSegmentSize;
    }
    static public int getMaxSegmentDuration() {
        return mMaxSegmentDuration;
    }
    public long duration() {
        if (mMode == 1 && (mLastSegment || mDuration == 0)) {
            load(3);
        }
        return mDuration;
    }
    public void setDuration(long duration) {
        mDuration = duration;
        load(1);
    }
    public long getStartTime() {
        if (mMode == 2) {
            return mStartTime;
        }
        if (mLoadLevel < 1) {
            load(1);
        }
        if (mMode == 1 && mStartTime == 0) {
            load(3);
        }
        return mStartTime;
    }
    public void setStartTime(long time) {
        mStartTime = time;
    }
    public long getPausedTime() {
        if (mMode == 1) { throw new RuntimeException("Cannot do this under Playback situation"); }
        final long timeSpent = mLastWriteTimestamp - mFirstWriteTimestamp;
        final long pausedTime = timeSpent - mDuration;
        final boolean cond1 = mFirstWriteTimestamp > 0;
        final boolean cond2 = pausedTime >= 0;
        return (cond1 && cond2) ? pausedTime : 0L;
    }
    public String getTsPath() {
        return mTsPath;
    }
    public String getIndexPath() {
        return mIndexPath;
    }
    public boolean isClosed() {
        return (mTsFile == null);
    }
    public int getLoadLevel() {
        return mLoadLevel;
    }
    public JDvrSegmentTimeOffsetIndex getOffsetOf(final long time, boolean iframe_only) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        Integer i = findMatchingIndexByTimeOffset(time, iframe_only);
        final int len = mTimeOffsetIndexArray.size();
        if (i == null) {
            i = len-1;
        }
        return (i >= 0 && len > i) ? mTimeOffsetIndexArray.get(i) : null;
    }
    public long getPtsOf(final long time) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        Integer i = findMatchingIndexByTimeOffset(time, false);
        if (i == null) {
            i = mTimeOffsetIndexArray.size()-1;
        }
        return mTimeOffsetIndexArray.get(i).pts;
    }
    public int getIFrameSizeOf(final long time) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        Integer i = findMatchingIndexByTimeOffset(time, true);
        return (i != null) ? mTimeOffsetIndexArray.get(i).iframe_size : 0;
    }
    public Long getTimeOffsetOf(final long offset) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        Integer i = findMatchingIndexByOffset(offset);
        return (i != null) ? mTimeOffsetIndexArray.get(i).time : null;
    }
    public void setLastSegment(boolean isOrNot) {
        this.mLastSegment = isOrNot;
    }
    public ArrayList<JDvrStreamInfo> findMatchingStreamsInfo(long time) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        if (mLoadLevel < 4) {
            load(4);
        }
        return (mTimeStreamIndexArray.size() > 0) ? mTimeStreamIndexArray.get(0).pids : null;
    }
    public int error() {
        return mErrorFlag;
    }
    public String getInitialCASMetaData() {
        if (mTimeStreamIndexArray.size() > 0) {
            final JDvrSegmentTimeStreamIndex idx0 = mTimeStreamIndexArray.get(0);
            if (idx0.cas_metadata != null && idx0.cas_metadata.length() > 0) {
                return mTimeStreamIndexArray.get(0).cas_metadata;
            }
        }
        JDvrSegmentTimeOffsetIndex idx1 = mTimeOffsetIndexArray.stream()
                .filter(i -> i.cas_metadata != null && i.cas_metadata.length() > 0)
                .findFirst().orElse(null);
        return (idx1 != null) ? idx1.cas_metadata : null;
    }
    public String getCASMetaDataOf(long timeOffset) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        final int arr_size = mTimeOffsetIndexArray.size();
        final int pos = IntStream.range(0,arr_size).map(i -> arr_size-i-1).filter(i -> {
            final JDvrSegmentTimeOffsetIndex idx = mTimeOffsetIndexArray.get(i);
            return idx.time <= timeOffset && idx.cas_metadata != null && idx.cas_metadata.length()>0;
        }).findFirst().orElse(-1);
        return (pos >= 0) ? mTimeOffsetIndexArray.get(pos).cas_metadata : null;
    }
    public ArrayList<JDvrNewlyReadIndex> getNewlyReadIndexArray() {
        return mNewlyReadIndexArray;
    }
    // Private functions
    private JDvrSegmentTimeOffsetIndex parseTimeOffsetIndex(final String line) {
        try {
            JsonReader reader = new JsonReader(new StringReader(line));
            long timeOffset = -1;
            long offset = -1;
            long pts = 0;
            int iframe_size = 0;
            String cas_metadata = "";
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                switch (name) {
                    case "time":
                        timeOffset = reader.nextLong();
                        break;
                    case "offset":
                        offset = reader.nextLong();
                        break;
                    case "pts":
                        pts = reader.nextLong();
                        break;
                    case "iframe_size":
                        iframe_size = reader.nextInt();
                        break;
                    case "cas_metadata":
                        cas_metadata = reader.nextString();
                        break;
                    default:
                        reader.skipValue();
                        break;
                }
            }
            reader.endObject();
            if (timeOffset >= 0 && offset >= 0) {
                return new JDvrSegmentTimeOffsetIndex(timeOffset,offset,pts,iframe_size,cas_metadata);
            }
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
        }
        return null;
    }
    private JDvrSegmentTimeStreamIndex parseTimeStreamIndex(final String line) {
        JsonReader reader = new JsonReader(new StringReader(line));
        long timeOffset = -1;
        long timeOffsetFromOrigin = -1;
        int id = -1;
        ArrayList<JDvrStreamInfo> pids = new ArrayList<>();
        String cas_metadata = "";
        try {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                switch (name) {
                    case "time":
                        timeOffset = reader.nextLong();
                        break;
                    case "time_offset_from_origin":
                        timeOffsetFromOrigin = reader.nextLong();
                        break;
                    case "id":
                        id = reader.nextInt();
                        break;
                    case "pids":
                        reader.beginArray();
                        while (reader.hasNext()) {
                            int pid = -1;
                            int type = -1;
                            int format = -1;
                            reader.beginObject();
                            while (reader.hasNext()) {
                                String name2 = reader.nextName();
                                switch (name2) {
                                    case "pid":
                                        pid = reader.nextInt();
                                        break;
                                    case "type":
                                        type = reader.nextInt();
                                        break;
                                    case "format":
                                        format = reader.nextInt();
                                        break;
                                    default:
                                        reader.skipValue();
                                        break;
                                }
                            }
                            reader.endObject();
                            if (pid != -1 && type != -1 && format != -1) {
                                pids.add(new JDvrStreamInfo(pid, type, format));
                            }
                        }
                        reader.endArray();
                        break;
                    case "cas_metadata":
                        cas_metadata = reader.nextString();
                        break;
                    default:
                        reader.skipValue();
                        break;
                }
            }
            reader.endObject();
            if (timeOffset >= 0 && timeOffsetFromOrigin >= 0 && pids.size() > 0) {
                return new JDvrSegmentTimeStreamIndex(timeOffset,timeOffsetFromOrigin,id,pids,cas_metadata);
            }
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
        }
        return null;
    }
    Long findPtsFrom(long pts, long timeOffsetFrom) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        load(4);
        final int len = mTimeOffsetIndexArray.size();
        final Integer i = findMatchingIndexByTimeOffset(timeOffsetFrom, false);
        if (i == null) {
            return null;
        }
        for (int j=i; j<mTimeOffsetIndexArray.size()-1; j++) {
            final JDvrSegmentTimeOffsetIndex idx0 = mTimeOffsetIndexArray.get(j);
            final JDvrSegmentTimeOffsetIndex idx1 = mTimeOffsetIndexArray.get(j+1);
            if ( j >= 0 && idx0.pts <= pts && pts < idx1.pts) { // handle common condition
                return idx0.time;
            } else if (j == 0 && pts < idx0.pts && idx0.pts - pts <= JDvrFile.mPtsMargin) { // handle boundary condition 1
                return idx0.time;
            } else if (j+2 == len && pts >= idx1.pts && pts - idx1.pts <= JDvrFile.mPtsMargin) { // handle boundary condition 2
                return idx1.time;
            } else if (idx0.pts > idx1.pts) { // handle loop condition
                if (idx1.pts > pts && idx1.pts - pts <= JDvrFile.mPtsMargin) {
                    return idx1.time;
                } else if (pts > idx0.pts && pts - idx0.pts <= JDvrFile.mPtsMargin) {
                    return idx1.time;
                }
            }
        }
        return null;
    }
    private Integer findMatchingIndexByOffset(long offset) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        int len = mTimeOffsetIndexArray.size();
        final boolean cond1 = (len == 0);
        final boolean cond2 = (!cond1 && mTimeOffsetIndexArray.get(len - 1).offset < offset);
        final boolean cond3 = (mLoadLevel < 4);
        final boolean cond4 = (mLoadLevel == 4);
        if (cond1 || cond3 || (cond2 && cond4)) {
            load(4);
            len = mTimeOffsetIndexArray.size();
            if (len == 0) {
                return null;
            }
        }
        final JDvrSegmentTimeOffsetIndex ref = new JDvrSegmentTimeOffsetIndex(0L,offset,0L);
        int i = Collections.binarySearch(mTimeOffsetIndexArray,ref,mIndexOffsetCmp);
        if (i >= len) {
            return null;
        } else if (i < 0) {
            i = -(i+2);
            if (i == -1) {
                i=0;
            }
        }
        return i;
    }
    private Integer findMatchingIndexByTimeOffset(long time, boolean iframe_only) {
        if (mMode == 0) { throw new RuntimeException("Cannot do this under Recording situation"); }
        int len = mTimeOffsetIndexArray.size();
        final boolean cond1 = (len == 0);
        final boolean cond2 = (!cond1 && mTimeOffsetIndexArray.get(len - 1).time < time);
        final boolean cond3 = (mLoadLevel < 4);
        final boolean cond4 = (mLoadLevel == 4);
        if (cond1 || cond3 || (cond2 && cond4)) {
            load(4);
            len = mTimeOffsetIndexArray.size();
            if (len == 0) {
                return null;
            }
        }
        final JDvrSegmentTimeOffsetIndex ref = new JDvrSegmentTimeOffsetIndex(time,0L,0L);
        int i = Collections.binarySearch(mTimeOffsetIndexArray,ref,mIndexTimeCmp);
        if (i >= len) {
            return null;
        } else if (i < 0) {
            i = -(i+2);
            if (i == -1) {
                i=0;
            }
        }
        if (iframe_only) {
            final JDvrSegmentTimeOffsetIndex firstIframe = mTimeOffsetIndexArray.stream().filter(idx -> idx.iframe_size>0).findFirst().orElse(null);
            if (firstIframe != null) {
                if (time <= firstIframe.time) {
                    for (int j = 0; j < Math.min(len, 7); j++) {
                        if (mTimeOffsetIndexArray.get(j).iframe_size > 0) {
                            return j;
                        }
                    }
                }
                for (int j=i; j>Math.max(i-7,0); j--) {
                    if (mTimeOffsetIndexArray.get(j).iframe_size > 0) {
                        return j;
                    }
                }
                return null;
            }
        }
        return i;
    }
}
