package com.droidlogic.jdvrlib;

import static com.amlogic.asplayer.api.AVSyncMode.AMASTER;
import static com.droidlogic.jdvrlib.JDvrCommon.JDvrStreamType.STREAM_TYPE_OTHER;

import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.util.Log;
import android.util.Pair;

import com.amlogic.asplayer.api.ASPlayer;
import com.amlogic.asplayer.api.InputBuffer;
import com.amlogic.asplayer.api.StreamType;
import com.amlogic.asplayer.api.TsPlaybackListener;
import com.amlogic.asplayer.api.VideoTrickMode;
import com.droidlogic.jdvrlib.OnJDvrPlayerEventListener.JDvrPlayerEvent;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;

public class JDvrPlayer implements JDvrMessage {
    private static class JDvrPlaybackSession {
        public final static int START_STATE             = 0;
        public final static int INITIAL_STATE           = 1;
        public final static int STARTING_STATE          = 2;
        public final static int SMOOTH_PLAYING_STATE    = 3;
        public final static int SKIPPING_PLAYING_STATE  = 4;
        public final static int PAUSED_STATE            = 5;
        public final static int STOPPING_STATE          = 6;

        // Player State
        private int mState = START_STATE;
        // Statuses
        private boolean mControllerToStart = false;
        private boolean mControllerToPause = false;
        private boolean mControllerToExit = false;
        private final int mSessionNumber;
        private boolean mIsStarting = false;
        private boolean mIsStopping = false;
        private boolean mHaveStopped = true;
        private boolean mIsEOS = false;
        private double mCurrentSpeed = 0.0d;
        private double mTargetSpeed = 1.0d;
        private Integer mTargetSeekPos = 0;      // in seconds
        private boolean mFirstVideoFrameReceived = false;
        private boolean mFirstAudioFrameReceived = false;
        private long mTimestampOfLastProgressNotify = 0;
        private long mTimestampOfLastModifiedTimeCheck = 0;
        private long mTimestampOfDataComing = 0;
        private boolean mRecordingIsUpdatedLately = true;
        private boolean mHasPausedDecoding = false;
        private boolean mVideoDecoderInitReceived = false;
        private boolean mAudioDecoderInitReceived = false;
        private boolean mFatalIOError = false;
        private boolean mIsEncryptedRecording;
        private int mEncryptionMode;
        private boolean mDTVKitPMTAcquired = false;
        private boolean mCASReady = false;
        private boolean mStartingPhaseSeek1Done = false;
        private boolean mStartingPhaseSeek2Done = false;
        private boolean mIsTimeshift = false;
        private boolean mReachedEOF = false;

        public JDvrPlaybackSession() {
            mSessionNumber = JDvrCommon.generateSessionNumber();
        }
        public int getSessionNumber() {
            return mSessionNumber;
        }
    }
    public static class JDvrPlaybackStatus {
        public final static int CONTROLLER_STATUS_TO_START  = 0x200;
        public final static int CONTROLLER_STATUS_TO_PAUSE  = 0x201;
        public final static int CONTROLLER_STATUS_TO_EXIT   = 0x202;
        public final static int CONTROLLER_STATUS_TO_SET_SPEED  = 0x203;
        public final static int CONTROLLER_STATUS_TO_SEEK   = 0x204;
        public final static int DTVKIT_STATUS_PMT_ACQUIRED = 0x210;
        public final static int CAS_STATUS_READY = 0x211;
        public final static int RECORDER_STATUS_FILE_MODIFIED = 0x212;
        public final static int CAS_STATUS_METADATA_UPDATE = 0x213;
    }
    public static class JDvrPlaybackProgress {
        public int sessionNumber;
        public int state;
        public double speed;
        public long currTime;    // in ms, from origin
        public long startTime;   // in ms, from origin
        public long endTime;     // in ms, from origin
        public long duration;    // in ms
        public int currSegmentId;
        public int firstSegmentId;
        public int lastSegmentId;
        public int numberOfSegments;
        @Override
        public String toString() {
            return "{" +
                    "\"sessionNumber\":" + sessionNumber +
                    ", \"state\":" + state +
                    ", \"speed\":" + speed +
                    ", \"currTime\":" + currTime +
                    ", \"startTime\":" + startTime +
                    ", \"endTime\":" + endTime +
                    ", \"duration\":" + duration +
                    ", \"currSegmentId\":" + currSegmentId +
                    ", \"firstSegmentId\":" + firstSegmentId +
                    ", \"lastSegmentId\":" + lastSegmentId +
                    ", \"numberOfSegments\":" + numberOfSegments +
                    '}';
        }
    }
    private final int EXIT_THRESHOLD = 1000;    // in ms
    private final static int interval1 = 1000;   // in ms
    private final static int interval2 = 300;   // in ms
    private final boolean mIsAudioOnly;
    private final int mReadLen;  // in bytes
    private final JDvrPlaybackSession mSession = new JDvrPlaybackSession();
    private final String TAG = getLogTAG("");
    private final String TAG1 = getLogTAG("Tag1");
    private final String TAG2 = getLogTAG("Tag2");
    private final ASPlayer mASPlayer;
    private JDvrFile mJDvrFile;
    private final JDvrPlayerSettings mSettings;
    private final OnJDvrPlayerEventListener mListener;
    private final HandlerThread mPlaybackThread = new HandlerThread("JDvrPlayer task");
    private final Handler mPlaybackHandler;
    private InputBuffer mPendingInputBuffer;
    private boolean mBufferSelfEncrypted = false;
    private boolean mIsPlaybackNotified = false;
    private long mLastTrickModeTimestamp = 0L;
    private long mLastTrickModeTimeOffset = 0L;
    private final ArrayList<Pair<Long,Long>> mLastModifiedRecords = new ArrayList<>();
    private long mLastPts = 0L;     // Original PTS in 90KHz
    private long mEndTime = 0L;
    private long mPlayingTime = 0L;
    private int mLastIframeSize = 0;
    private Message mLastNotifiedCASMsg = null;
    private String mServiceKey;
    private JDvrMessage mCounterpartJDvrRecorder;
    private Bundle mInfoFromRecorder = new Bundle();
    private JDvrCipher mCipher = null;
    private final ArrayList<Integer> mDataInjectRecords = new ArrayList<>();
    private final ArrayList<Long> mPtsRecords = new ArrayList<>();
    private final int mTsBufInitialSize = 188*1000;
    private byte mTsBuf[] = new byte [mTsBufInitialSize];
    private long mBufferingLogTime = 0;      // in sec

    // Callbacks
    private final Handler.Callback mPlaybackCallback = message -> {
        // Rules:
        // 1. Update status
        // 2. Do *NOT* update state
        // 3. Do *NOT* call ASPlayer APIs
        if (message.what == JDvrPlaybackStatus.CONTROLLER_STATUS_TO_START) {
            mSession.mControllerToStart = true;
            mSession.mTargetSpeed = 1.0d;
        } else if (message.what == JDvrPlaybackStatus.CONTROLLER_STATUS_TO_PAUSE) {
            mSession.mControllerToPause = true;
            mSession.mTargetSpeed = 0.0d;
        } else if (message.what == JDvrPlaybackStatus.CONTROLLER_STATUS_TO_EXIT) {
            mSession.mControllerToExit = true;
            mSession.mControllerToStart = false;
            mSession.mControllerToPause = false;
        } else if (message.what == JDvrPlaybackStatus.CONTROLLER_STATUS_TO_SET_SPEED) {
            mSession.mTargetSpeed = (Double) message.obj;
            mSession.mControllerToPause = (mSession.mTargetSpeed == 0.0d);
        } else if (message.what == JDvrPlaybackStatus.CONTROLLER_STATUS_TO_SEEK) {
            mSession.mTargetSeekPos = (Integer) message.obj;
        } else if (message.what == JDvrPlaybackStatus.DTVKIT_STATUS_PMT_ACQUIRED) {
            mSession.mDTVKitPMTAcquired = true;
            Log.d(TAG,"DTVKIT_STATUS_PMT_ACQUIRED is received");
        } else if (message.what == JDvrPlaybackStatus.CAS_STATUS_METADATA_UPDATE) {
            String str = message.obj.toString();
            Log.d(TAG,"CAS_STATUS_METADATA_UPDATE is received, meta str:"+str);
            mCounterpartJDvrRecorder = JDvrMessageServiceLocator.getCounterpart(mServiceKey);
            if (mCounterpartJDvrRecorder != null) { // timeshift
                Log.d(TAG,"forward PVR_METADATA to JDvrRecorder");
                Message msg = Message.obtain(message);
                msg.what = JDvrRecorder.JDvrRecordingStatus.CAS_STATUS_PVR_METADATA;
                mCounterpartJDvrRecorder.sendMessage(msg);
            } else { // normal playback
                mJDvrFile.updateCASMetaData(str);
            }
        } else if (message.what == JDvrPlaybackStatus.CAS_STATUS_READY) {
            mSession.mCASReady = true;
            Log.d(TAG,"CAS_STATUS_READY is received");
        } else if (message.what == JDvrPlaybackStatus.RECORDER_STATUS_FILE_MODIFIED) {
            mInfoFromRecorder = (Bundle) message.obj;
            if (mJDvrFile != null && mSession.mState != JDvrPlaybackSession.INITIAL_STATE) {
                mJDvrFile.setListContent(mInfoFromRecorder.getString("listContent"));
            }
        }
        return false;
    };
    private final Runnable mStateMachineRunnable = new Runnable() {
        @Override
        public void run() {
            // Before post, remove any state machine runnable in the queue.
            mPlaybackHandler.removeCallbacks(this);
            // Schedule it to run 20 ms later which will result in a loop execution of state machine runnable.
            try {
                mPlaybackHandler.postDelayed(this, 20L);
            } catch (IllegalStateException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                e.printStackTrace();
                return;
            }
            updateState();
            if (mSession.mState == JDvrPlaybackSession.START_STATE) {
                handlingStartState();
            } else if (mSession.mState == JDvrPlaybackSession.INITIAL_STATE) {
                handlingInitialState();
            } else if (mSession.mState == JDvrPlaybackSession.STARTING_STATE) {
                handlingStartingState();
            } else if (mSession.mState == JDvrPlaybackSession.SMOOTH_PLAYING_STATE) {
                handlingSmoothPlayingState();
            } else if (mSession.mState == JDvrPlaybackSession.SKIPPING_PLAYING_STATE) {
                handlingSkippingPlayingState();
            } else if (mSession.mState == JDvrPlaybackSession.PAUSED_STATE) {
                handlingPausedState();
            } else if (mSession.mState == JDvrPlaybackSession.STOPPING_STATE) {
                handlingStoppingState();
            }
        }
    };
    private final Runnable mSegmentsMonitor = new Runnable() {
        @Override
        public void run() {
            mPlaybackHandler.removeCallbacks(this);
            try {
                mPlaybackHandler.postDelayed(this, 1000L);
            } catch (IllegalStateException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                e.printStackTrace();
                return;
            }
            if (mSession.mState == JDvrPlaybackSession.INITIAL_STATE || mJDvrFile == null) {
                return;
            }
            // Edge condition handling
            final int idFirst = mJDvrFile.getFirstSegmentId();
            final int idFirst2 = mInfoFromRecorder.getInt("firstSegmentId",-1);
            final int idCurr = mJDvrFile.getSegmentIdBeingRead();
            final int count = mJDvrFile.getNumberOfSegments();
            final long limitSize = mJDvrFile.getLimitSize();            // in bytes
            final int limitDuration = mJDvrFile.getLimitDuration();     // in sec
            final long currSize = mJDvrFile.size();                     // in bytes
            final int currDuration = (int)(mJDvrFile.duration()/1000);  // in sec
            final int rate = (currDuration > 0) ? (int)(currSize/currDuration) : 0; // in bytes/sec
            final boolean cond1 = JDvrFile.isEffectiveLimitSize(limitSize) && (limitSize - currSize <= 5L * rate);
            final boolean cond2 = JDvrFile.isEffectiveLimitDuration(limitDuration) && (limitDuration - currDuration <= 5);
            final boolean cond3 = (idFirst2 > idFirst);
            final boolean cond4 = (idCurr <= idFirst);
            final boolean cond5 = (count > 1);
            if ((cond1 || cond2 || cond3) && cond4 && cond5) {
                Log.d(TAG,"EDGE_LEAVING conditions meet, 1:"+cond1+" 2:"+cond2+" 3:"+cond3+" 4:"+cond4+" 5:"+cond5);
                final long newTime = mJDvrFile.getStartTime(idFirst+1); // in ms
                if (newTime != -1) {
                    int newTimeInSec = (int)newTime/1000+1;
                    innerSeek(newTimeInSec);
                    Message msg = new Message();
                    msg.what = JDvrPlayerEvent.NOTIFY_EDGE_LEAVING;
                    msg.arg1 = newTimeInSec;
                    onJDvrPlayerEvent(msg);
                } else {
                    Log.w(TAG,"Fails to get the start time of seg#"+(idFirst+1)+", thereby being unable to seek for EDGE_LEAVING");
                }
            }
            final int idLast = mInfoFromRecorder.getInt("lastSegmentId",-1);
            final int idNext = mJDvrFile.getLastSegmentId()+1;
            if (idLast >= idNext) {
                mJDvrFile.addSegment();
            }
            if (mSession.mIsTimeshift && cond3) {
                mJDvrFile.removeSegment(idFirst);
            }
        }
    };

    private final Executor mPlayerExecutor = new Executor() {
        public void execute(Runnable r) {
            if (!mPlaybackHandler.post(r)) {
                Log.w(TAG, "Playback Handler is shutting down");
            }
        }
    };
    private void onJDvrPlayerEvent(final Message msg) {
        if (Looper.myLooper() == mPlaybackHandler.getLooper()) {
            mListener.onJDvrPlayerEvent(msg);
        } else {
            mPlaybackHandler.post(() -> {
                mListener.onJDvrPlayerEvent(msg);
            });
        }
    }
    private final TsPlaybackListener mTsPlaybackListener = new TsPlaybackListener() {
        @Override
        public void onPlaybackEvent(PlaybackEvent playbackEvent) {
            if (!(playbackEvent instanceof TsPlaybackListener.PtsEvent)) {
                Log.d(TAG,"onPlaybackEvent "+playbackEvent.getClass().getSimpleName());
            }
            if (playbackEvent instanceof TsPlaybackListener.VideoFirstFrameEvent) {
                mPlaybackHandler.postAtFrontOfQueue(() -> mSession.mFirstVideoFrameReceived = true);
            } else if (playbackEvent instanceof TsPlaybackListener.AudioFirstFrameEvent) {
                mPlaybackHandler.postAtFrontOfQueue(() -> mSession.mFirstAudioFrameReceived = true);
            } else if (playbackEvent instanceof TsPlaybackListener.VideoDecoderInitCompletedEvent) {
                mPlaybackHandler.postAtFrontOfQueue(() -> mSession.mVideoDecoderInitReceived = true);
            } else if (playbackEvent instanceof TsPlaybackListener.AudioDecoderInitCompletedEvent) {
                mPlaybackHandler.postAtFrontOfQueue(() -> mSession.mAudioDecoderInitReceived = true);
            } else if (playbackEvent instanceof TsPlaybackListener.PtsEvent) {
                final long curTs = SystemClock.elapsedRealtime();
                final TsPlaybackListener.PtsEvent evt = (PtsEvent) playbackEvent;
                // Here the pts from ASPlayer is in microsecond (us). Convert it to original MPEG PTS in 90KHz.
                final long pts = ((PtsEvent) playbackEvent).getPts() * 90 / 1000 + 1;
                final boolean cond1 = (pts > 0);
                if (cond1 && (mIsAudioOnly && evt.getStreamType() == StreamType.AUDIO
                        || !mIsAudioOnly && evt.getStreamType() == StreamType.VIDEO)) {
                    mLastPts = pts;
                    //Log.d(TAG,"pts:"+mLastPts);
                    mPtsRecords.add(pts);
                    if (!mPlaybackHandler.hasCallbacks(mPtsRunnable)) {
                        mPlaybackHandler.post(mPtsRunnable);
                    }
                }
            }
        }
    };
    private final Runnable mPtsRunnable = new Runnable() {
        @Override
        public void run() {
            if (mSession.mState == JDvrPlaybackSession.INITIAL_STATE || mJDvrFile == null) {
                return;
            }
            //Log.d(TAG,"pts:"+mLastPts);
            mJDvrFile.updateLastPts(mLastPts);
        }
    };
    private final Runnable mASPlayerMonitor = new Runnable() {
        @Override
        public void run() {
            mPlaybackHandler.removeCallbacks(this);
            try {
                mPlaybackHandler.postDelayed(this, 1000L);
            } catch (IllegalStateException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                e.printStackTrace();
                return;
            }
            final int remain = (mPendingInputBuffer != null ? mPendingInputBuffer.mBufferSize : 0);
            final int injected = mDataInjectRecords.stream().filter(n -> n>0).mapToInt(Integer::intValue).sum()/1024;
            final int numErrBusy = (int) mDataInjectRecords.stream().filter(n -> n==-5).count();
            final int numErrOther = (int) mDataInjectRecords.stream().filter(n -> n<0&&n!=-5).count();
            Log.d(TAG1, "injected "+injected+" KB, ERROR_BUSY "+numErrBusy+", other errors "+numErrOther+", pending "+remain+" bytes");
            mDataInjectRecords.clear();
            ArrayList<Long> arr = mPtsRecords;
            try {
                ArrayList<Long> arr2 = IntStream.range(0, arr.size()).filter(i -> i == 0 || i == arr.size() - 1 ||
                                !((arr.get(i - 1) < arr.get(i) && arr.get(i) < arr.get(i + 1)) || (arr.get(i - 1) > arr.get(i) && arr.get(i) > arr.get(i + 1))))
                        .mapToObj(mPtsRecords::get).collect(Collectors.toCollection(ArrayList::new));
                final int ptsTimeSpan = (arr2.size() > 0) ? IntStream.range(0, arr2.size() - 1).map(i -> (int) Math.max(0, arr2.get(i + 1) - arr2.get(i))).sum() : 0;
                Log.d(TAG2, "received " + mPtsRecords.size() + " valid pts, time span: " + (ptsTimeSpan / 90) + " ms, "
                        + (arr2.size() > 2 ? "pts looped, " : "") + "outline: " + arr2.stream().map(String::valueOf).collect(Collectors.joining("...")));
            } catch (NullPointerException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            }
            mPtsRecords.clear();

        }
    };

    // Public APIs
    /**
     * Constructs a JDvrPlayer instance.
     * It results in the running of playback thread and corresponding state machine.
     *
     * @param asplayer An ASPlayer instance.
     * @param file A JDvrFile instance.
     * @param settings A JDvrPlayerSettings instance.
     * @param executor An Executor instance that executes submitted Runnable tasks.
     * @param listener An OnJDvrPlayerEventListener instance for receiving JDvrPlayer notifications.
     */
    public JDvrPlayer(ASPlayer asplayer, JDvrFile file, JDvrPlayerSettings settings,
                      Executor executor, OnJDvrPlayerEventListener listener) {
        Log.d(TAG,"JDvrLibAPI JDvrPlayer.ctor "+file.getPathPrefix());
        mASPlayer = asplayer;
        mJDvrFile = file;
        // Ensure cleanup thread is alive for playback session tracking
        JDvrCleanupThread.getInstance().start();
        mSettings = (settings == null) ? JDvrPlayerSettings.builder().build() : settings;
        mListener = ((listener != null) ? listener : new JNIJDvrPlayerListener(this));
        Log.d(TAG,"calling ASPlayer.addPlaybackListener at "+JDvrCommon.getCallerInfo(3));
        mASPlayer.addPlaybackListener(mTsPlaybackListener);
        mASPlayer.setSyncMode(AMASTER);
        mSession.mIsEncryptedRecording = mJDvrFile.isEncrypted();
        mSession.mEncryptionMode = mJDvrFile.getEncryptionMode();
        mSession.mIsTimeshift = mJDvrFile.isTimeshift();
        mPlaybackThread.start();
        mPlaybackHandler = new Handler(mPlaybackThread.getLooper(),mPlaybackCallback);
        mServiceKey = TAG+","+mJDvrFile.getPathPrefix();
        mIsAudioOnly = (mJDvrFile.getVideoPID() == 0x1fff);
        mReadLen = mIsAudioOnly ? 188*100 : 188*1000;
        JDvrMessageServiceLocator.registerService(mServiceKey,this);
        mCounterpartJDvrRecorder = JDvrMessageServiceLocator.getCounterpart(mServiceKey);
        if (mCounterpartJDvrRecorder != null) {
            Message msg = new Message();
            msg.what = JDvrRecorder.JDvrRecordingStatus.PLAYER_STATUS_UP;
            mCounterpartJDvrRecorder.sendMessage(msg);
        }
        if (mSession.mIsEncryptedRecording && mSession.mEncryptionMode == 3) {
            try {
                mCipher = new JDvrCipher(Cipher.DECRYPT_MODE);
            } catch (Exception e) {
                Log.e(TAG, "Failed to create JDvrCipher, e:" + e);
            }
        }
        mPlaybackHandler.postDelayed(mStateMachineRunnable,10);
        mPlaybackHandler.post(mSegmentsMonitor);
        mPlaybackHandler.post(mASPlayerMonitor);
        Log.d(TAG,"Leaving JDvrPlayer.ctor");
    }
    /**
     * Start playing a recording or resume a paused playback.
     *
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean play() {
        Log.d(TAG,"JDvrLibAPI JDvrPlayer.play");
        mPlaybackHandler.sendMessage(
                mPlaybackHandler.obtainMessage(JDvrPlaybackStatus.CONTROLLER_STATUS_TO_START,null));
        return true;
    }
    /**
     * Stop a playback.
     *
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean stop() {
        Log.d(TAG,"JDvrLibAPI JDvrPlayer.stop");
        final long ts1 = SystemClock.elapsedRealtime();
        if (mPlaybackThread.isAlive()) {
            mPlaybackHandler.postAtFrontOfQueue(() -> mSession.mControllerToExit = true);
        }
        try {
            mPlaybackThread.join(5*1000);
        } catch (InterruptedException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
        }
        final long diff = SystemClock.elapsedRealtime() - ts1;
        if (diff >= 1000) {
            Log.w(TAG, "JDvrPlayer.stop took too long time " + diff + "ms");
        } else {
            Log.d(TAG, "JDvrPlayer.stop took " + diff + "ms");
        }
        return !mPlaybackThread.isAlive();
    }
    /**
     * Pause a playback. It can be resumed later by calling play()
     *
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean pause() {
        Log.d(TAG,"JDvrLibAPI JDvrPlayer.pause");
        mPlaybackHandler.sendMessage(
                mPlaybackHandler.obtainMessage(JDvrPlaybackStatus.CONTROLLER_STATUS_TO_PAUSE,null));
        return true;
    }
    /**
     * Set playback speed.
     *
     * @param speed The playback speed.
     *              (2.0, 16.0]:    fast forward skipping playing at high speed.
     *              (1.0, 2.0]:     fast forward smooth playing.
     *              == 1.0:         playing at original speed.
     *              (0.0, 1.0):     slow forward smooth playing.
     *              == 0.0:         pause playing.
     *              [-16.0, 0.0):   backward skipping playing.
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean setSpeed(double speed) {
        Log.d(TAG,"JDvrLibAPI JDvrPlayer.setSpeed "+speed);
        mPlaybackHandler.sendMessage(
                mPlaybackHandler.obtainMessage(JDvrPlaybackStatus.CONTROLLER_STATUS_TO_SET_SPEED,speed));
        return true;
    }
    /**
     * Seek to a specific time position.
     *
     * @param seconds The target seeking time position in seconds.
     *                It refers to the original time (say it 'origin') when the recording was initially made.
     *                The seconds should always refer to origin even if earliest segments are removed
     *                under timeshift condition.
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean seek(int seconds) {
        Log.d(TAG,"JDvrLibAPI JDvrPlayer.seek to "+seconds+"s ("+seconds/3600+":"+seconds%3600/60+":"+seconds%60+")");
        final long start = mJDvrFile.getStartTime();
        final long end = mJDvrFile.getStartTime() + mJDvrFile.duration();
        if (seconds * 1000L < start || seconds * 1000L > end) {
            Log.e(TAG, "seek position "+seconds+"s is out of range ("+start+","+end+")");
            return false;
        }
        return innerSeek(seconds);
    }
    /**
     * Send a message to player.
     *
     * @param msg the message to be sent.
     * @return true if operation is successful, or false if there is any problem.
     */
    @Override
    public boolean sendMessage (final Message msg) {
        if (msg.what != JDvrPlaybackStatus.RECORDER_STATUS_FILE_MODIFIED) {
            Log.d(TAG, "JDvrLibAPI JDvrPlayer.sendMessage what:" + msg.what + ", arg1:" + msg.arg1 + ", arg2:" + msg.arg2);
        }
        if (msg.what == JDvrPlaybackStatus.DTVKIT_STATUS_PMT_ACQUIRED) {
            mPlaybackHandler.postAtFrontOfQueue(() -> {
                mSession.mDTVKitPMTAcquired = true;
                Log.d(TAG,"DTVKIT_STATUS_PMT_ACQUIRED is received");
                mStateMachineRunnable.run();
            });
        } else {
            mPlaybackHandler.sendMessage(msg);
        }
        return true;
    }

    // Private APIs

    // Private functions
    private void updateState() {
        // Rules:
        // 1. Check status but do *NOT* update status
        // 2. Update state
        // 3. Do *NOT* call ASPlayer APIs
        int prevState = mSession.mState;
        if (mSession.mState == JDvrPlaybackSession.START_STATE) {
            final boolean cond1 = (mASPlayer != null);
            final boolean cond2 = (mJDvrFile != null);
            if (cond1 && cond2) {
                mSession.mState = JDvrPlaybackSession.INITIAL_STATE;
                Log.i(TAG, "State transition: START => INITIAL");
            }
        } else if (mSession.mState == JDvrPlaybackSession.INITIAL_STATE) {
            final boolean cond1 = mSession.mIsStarting;
            if (cond1) {
                mSession.mState = JDvrPlaybackSession.STARTING_STATE;
                Log.i(TAG, "State transition: INITIAL => STARTING");
            }
        } else if (mSession.mState == JDvrPlaybackSession.STARTING_STATE) {
            final boolean cond1 = mSession.mFirstVideoFrameReceived;
            final boolean cond2 = isSmoothPlaySpeed(mSession.mTargetSpeed);
            final boolean cond3 = isSkippingPlaySpeed(mSession.mTargetSpeed);
            final boolean cond4 = (mSession.mTargetSpeed == 0.0d);
            final boolean cond5 = mSession.mFirstAudioFrameReceived;
            final boolean cond6 = mSession.mIsStopping;
            final boolean cond7 = mSession.mDTVKitPMTAcquired;
            final boolean cond8 = mSession.mStartingPhaseSeek2Done;
            if (cond7 && cond8 && (cond1 || cond5)) {
                if (cond2) {
                    mSession.mState = JDvrPlaybackSession.SMOOTH_PLAYING_STATE;
                    Log.i(TAG, "State transition: STARTING => SMOOTH_PLAYING");
                } else if (cond3) {
                    mSession.mState = JDvrPlaybackSession.SKIPPING_PLAYING_STATE;
                    Log.i(TAG, "State transition: STARTING => SKIPPING_PLAYING");
                } else if (cond4) {
                    mSession.mState = JDvrPlaybackSession.PAUSED_STATE;
                    Log.i(TAG, "State transition: STARTING => PAUSED");
                }
            }
            if (cond6) {
                mSession.mState = JDvrPlaybackSession.STOPPING_STATE;
                Log.i(TAG, "State transition: STARTING => STOPPING");
            }
        } else if (mSession.mState == JDvrPlaybackSession.SMOOTH_PLAYING_STATE) {
            final boolean cond1 = mSession.mIsStopping;
            final boolean cond2 = mSession.mIsEOS;
            final boolean cond3 = (mSession.mCurrentSpeed == 0.0d);
            final boolean cond4 = isSkippingPlaySpeed(mSession.mCurrentSpeed);
            if (cond1 || cond2) {
                mSession.mState = JDvrPlaybackSession.STOPPING_STATE;
                Log.i(TAG, "State transition: SMOOTH_PLAYING => STOPPING");
            } else if (cond3) {
                mSession.mState = JDvrPlaybackSession.PAUSED_STATE;
                Log.i(TAG, "State transition: SMOOTH_PLAYING => PAUSED");
            } else if (cond4) {
                mSession.mState = JDvrPlaybackSession.SKIPPING_PLAYING_STATE;
                Log.i(TAG, "State transition: SMOOTH_PLAYING => SKIPPING_PLAYING");
            }
        } else if (mSession.mState == JDvrPlaybackSession.SKIPPING_PLAYING_STATE) {
            final boolean cond1 = mSession.mIsStopping;
            final boolean cond2 = mSession.mIsEOS;
            final boolean cond3 = (mSession.mCurrentSpeed == 0.0d);
            final boolean cond4 = isSmoothPlaySpeed(mSession.mCurrentSpeed);
            if (cond1 || cond2) {
                mSession.mState = JDvrPlaybackSession.STOPPING_STATE;
                Log.i(TAG, "State transition: SKIPPING_PLAYING => STOPPING");
            } else if (cond3) {
                mSession.mState = JDvrPlaybackSession.PAUSED_STATE;
                Log.i(TAG, "State transition: SKIPPING_PLAYING => PAUSED");
            } else if (cond4) {
                mSession.mState = JDvrPlaybackSession.SMOOTH_PLAYING_STATE;
                Log.i(TAG, "State transition: SKIPPING_PLAYING => SMOOTH_PLAYING");
            }
        } else if (mSession.mState == JDvrPlaybackSession.PAUSED_STATE) {
            final boolean cond1 = isSmoothPlaySpeed(mSession.mCurrentSpeed) ;
            final boolean cond2 = isSkippingPlaySpeed(mSession.mCurrentSpeed);
            final boolean cond3 = mSession.mIsStopping;
            if (cond3) {
                mSession.mState = JDvrPlaybackSession.STOPPING_STATE;
                Log.i(TAG, "State transition: PAUSED => STOPPING");
            } else if (cond1) {
                mSession.mState = JDvrPlaybackSession.SMOOTH_PLAYING_STATE;
                Log.i(TAG, "State transition: PAUSED => SMOOTH_PLAYING");
            } else if (cond2) {
                mSession.mState = JDvrPlaybackSession.SKIPPING_PLAYING_STATE;
                Log.i(TAG, "State transition: PAUSED => SKIPPING_PLAYING");
            }
        } else if (mSession.mState == JDvrPlaybackSession.STOPPING_STATE) {
            final boolean cond1 = mSession.mHaveStopped;
            if (cond1) {
                mSession.mState = JDvrPlaybackSession.INITIAL_STATE;
                Log.i(TAG,"State transition: STOPPING => INITIAL");
            }
        }
        if (prevState != mSession.mState) {
            Message msg = new Message();
            if (mSession.mState == JDvrPlaybackSession.INITIAL_STATE) {
                msg.what = JDvrPlayerEvent.NOTIFY_INITIAL_STATE;
            } else if (mSession.mState == JDvrPlaybackSession.STARTING_STATE) {
                msg.what = JDvrPlayerEvent.NOTIFY_STARTING_STATE;
                mIsPlaybackNotified = false;
            } else if (mSession.mState == JDvrPlaybackSession.SMOOTH_PLAYING_STATE) {
                msg.what = JDvrPlayerEvent.NOTIFY_SMOOTH_PLAYING_STATE;
                if (!mIsPlaybackNotified) {
                    mIsPlaybackNotified = true;
                    JDvrCleanupThread.getInstance().notifyPlaybackStarted(
                            mJDvrFile.getPathPrefix(),
                            mSession.mIsTimeshift
                                    ? JDvrCleanupThread.RECORD_TYPE_TIMESHIFT
                                    : JDvrCleanupThread.RECORD_TYPE_NORMAL);
                }
            } else if (mSession.mState == JDvrPlaybackSession.SKIPPING_PLAYING_STATE) {
                msg.what = JDvrPlayerEvent.NOTIFY_SKIPPING_PLAYING_STATE;
            } else if (mSession.mState == JDvrPlaybackSession.STOPPING_STATE) {
                msg.what = JDvrPlayerEvent.NOTIFY_STOPPING_STATE;
                JDvrCleanupThread.getInstance().notifyPlaybackStopped(
                        mJDvrFile.getPathPrefix());
            } else if (mSession.mState == JDvrPlaybackSession.PAUSED_STATE) {
                msg.what = JDvrPlayerEvent.NOTIFY_PAUSED_STATE;
            } else {
                Log.e(TAG,"Invalid state value: " + mSession.mState);
                return;
            }
            onJDvrPlayerEvent(msg);
        }
    }
    private String getLogTAG(final String sub) {
        return getClass().getSimpleName()+sub+"#"+mSession.getSessionNumber();
    }
    private void handlingStartState() {
    }
    private void handlingInitialState() {
        if (mSession.mControllerToExit || mSession.mIsEOS) {
            try { // Consider ASPlayer may have already been released at DTVKit side
                Log.d(TAG,"calling ASPlayer.removePlaybackListener at "+JDvrCommon.getCallerInfo(3));
                mASPlayer.removePlaybackListener(mTsPlaybackListener);
            } catch (NullPointerException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            }
            mPlaybackThread.quitSafely();
            if (mCounterpartJDvrRecorder != null) {
                Message msg = new Message();
                msg.what = JDvrRecorder.JDvrRecordingStatus.PLAYER_STATUS_DOWN;
                mCounterpartJDvrRecorder.sendMessage(msg);
            }
            JDvrMessageServiceLocator.unregisterService(mServiceKey);
            mCounterpartJDvrRecorder = null;
            mJDvrFile = null;
            mSession.mControllerToExit = false;
            mSession.mIsEOS = false;
        } else if ((mSession.mControllerToStart || mSession.mControllerToPause) && !mSession.mIsStarting) {
            mSession.mIsStarting = true;
            mSession.mHaveStopped = false;
        }
    }
    private void handlingStartingState() {
        boolean cond1 = mSession.mAudioDecoderInitReceived;
        final boolean cond2 = mSession.mVideoDecoderInitReceived;
        final boolean cond3 = !mSession.mRecordingIsUpdatedLately;
        boolean cond4 = (mSession.mTargetSeekPos != null);
        final boolean cond5 = mSession.mControllerToExit;
        final boolean cond6 = mSession.mIsEncryptedRecording;
        final boolean cond7 = mSession.mDTVKitPMTAcquired;
        final boolean cond8 = mSession.mCASReady;
        final boolean cond9 = !mSession.mStartingPhaseSeek1Done;
        boolean cond10 = !mSession.mStartingPhaseSeek2Done;
        final boolean cond11 = (mSession.mEncryptionMode == 3);
        final boolean cond12 = (mSession.mEncryptionMode == 0);
        final boolean cond13 = mSession.mControllerToPause;
        if (cond4 && (cond9 || (cond10 && cond7 && (cond8 || cond11 || cond12)))) {
            Log.d(TAG, "calling ASPlayer.flushDvr at " + JDvrCommon.getCallerInfo(3));
            mASPlayer.flushDvr();
            if (cond9) {
                mJDvrFile.seek(mSession.mTargetSeekPos * 1000, false);
                Log.d(TAG,"First seek to "+mSession.mTargetSeekPos+"s in starting phase");
                mSession.mStartingPhaseSeek1Done = true;
            } else {
                mJDvrFile.seek(mSession.mTargetSeekPos * 1000, !mIsAudioOnly);
                Log.d(TAG,"Second seek to "+mSession.mTargetSeekPos+"s in starting phase");
                mSession.mStartingPhaseSeek2Done = true;
                cond10 = false;
                notifyCASMetadata(mSession.mTargetSeekPos*1000);
                mSession.mTargetSeekPos = null;
                cond4 = false;
                if (mIsAudioOnly) {
                    Log.d(TAG,"waiting for the 2nd AudioDecoderInit");
                    cond1 = mSession.mAudioDecoderInitReceived = false;
                } else if (cond13) {
                    Log.d(TAG, "calling ASPlayer.setTrickMode(PAUSE_NEXT) at " + JDvrCommon.getCallerInfo(3));
                    mASPlayer.setTrickMode(VideoTrickMode.TRICK_MODE_PAUSE_NEXT);
                    Log.d(TAG,"calling ASPlayer.startFast(1.0) at "+JDvrCommon.getCallerInfo(3));
                    mASPlayer.startFast(1.0f);
                    mSession.mCurrentSpeed = 0.0d;
                }
                mDataInjectRecords.clear();
                mPtsRecords.clear();
            }
            mPendingInputBuffer = null;
        }
        if (cond5) {
            mSession.mIsStopping = true;
        }
        int n = 0;
        if (cond10 || (!mIsAudioOnly && cond2 || mIsAudioOnly && cond1)) {
            if (!cond6 || cond11 || !cond7 || cond8) {
                n = injectData(mReadLen);
                if (n == -1 && cond10 && cond4) {
                    Log.d(TAG,"Repeat data injection on reaching end in starting phase");
                    mJDvrFile.seek(mSession.mTargetSeekPos * 1000, false);
                }
            }
        }
        if (cond3 && n == -1) {
            mSession.mIsEOS = true;
        }
    }
    private void handlingSmoothPlayingState() {
        final long curTs = SystemClock.elapsedRealtime();
        final boolean cond1 = (mEndTime != 0 && mEndTime-mPlayingTime<EXIT_THRESHOLD);
        final boolean cond2 = mSession.mControllerToExit;
        final boolean cond3 = mSession.mControllerToPause;
        final boolean cond4 = (mSession.mTargetSeekPos != null);
        final boolean cond5 = mSession.mCurrentSpeed != mSession.mTargetSpeed;
        final boolean cond6 = isSmoothPlaySpeed(mSession.mTargetSpeed);
        final boolean cond7 = isSkippingPlaySpeed(mSession.mTargetSpeed);
        final boolean cond9 = !mSession.mRecordingIsUpdatedLately;
        final boolean cond13 = mSession.mFatalIOError;
        final boolean cond14 = !mSession.mIsTimeshift;
        final boolean cond15 = (curTs - mSession.mTimestampOfDataComing <= 3000) && mSession.mReachedEOF;
        mSession.mIsStarting = false;
        mSession.mControllerToStart = false;
        if (cond1 && cond9 && cond14) { // To STOPPING
            mSession.mIsEOS = true;
            mSession.mIsStopping = true;
        } else if (cond2 || cond13) { // To STOPPING
            mSession.mIsStopping = true;
        }
        if (cond5) { // Change speed
            if (cond6) { // To other SMOOTH speed
                if (mSession.mTargetSpeed == 1.0d) {
                    Log.d(TAG, "calling ASPlayer.setTrickMode(NONE) at " + JDvrCommon.getCallerInfo(3));
                    mASPlayer.setTrickMode(VideoTrickMode.NONE);
                } else {
                    Log.d(TAG,"calling ASPlayer.setTrickMode(SMOOTH) at "+JDvrCommon.getCallerInfo(3));
                    mASPlayer.setTrickMode(VideoTrickMode.TRICK_MODE_SMOOTH);
                }
                Log.d(TAG,"calling ASPlayer.startFast("+mSession.mTargetSpeed+") at "+JDvrCommon.getCallerInfo(3));
                mASPlayer.startFast((float)mSession.mTargetSpeed);
            } else if (cond7) { // To SKIPPING
                Log.d(TAG,"calling ASPlayer.flushDvr/flush at "+JDvrCommon.getCallerInfo(3));
                mASPlayer.flush();
                mASPlayer.flushDvr();
                Log.d(TAG,"calling ASPlayer.setTrickMode(IONLY_AVSYNC_BYPASS) at "+JDvrCommon.getCallerInfo(3));
                mASPlayer.setTrickMode(VideoTrickMode.TRICK_MODE_IONLY_AVSYNC_BYPASS);
                Log.d(TAG,"calling ASPlayer.startFast(" + mSession.mTargetSpeed + ") at "+JDvrCommon.getCallerInfo(3));
                mASPlayer.startFast((float)mSession.mTargetSpeed); // Should NOT give 1.0f to startFast here
                mLastTrickModeTimestamp = 0;
                mLastTrickModeTimeOffset = 0;
            } else if (cond3) { // To PAUSED
                Log.d(TAG,"calling ASPlayer.pauseVideoDecoding at "+JDvrCommon.getCallerInfo(3));
                mASPlayer.pauseVideoDecoding();
                mASPlayer.pauseAudioDecoding();
                mSession.mHasPausedDecoding = true;
            }
            speedTransition();
        }
        if (cond4) { // To seek
            mJDvrFile.seek(mSession.mTargetSeekPos*1000, false);
            notifyProgress();
            mSession.mTimestampOfLastProgressNotify = curTs;
            Log.d(TAG,"calling ASPlayer.flushDvr/flush at "+JDvrCommon.getCallerInfo(3));
            mASPlayer.flushDvr();
            mASPlayer.flush();
            mPendingInputBuffer = null;
            mSession.mTargetSeekPos = null;
            mPlaybackHandler.removeCallbacks(mPtsRunnable);
            if (mIsAudioOnly) {
                // For audio only, ASPlayer.flush call is async. Wait for a moment until flush completes.
                try { Thread.sleep(100); } catch (InterruptedException ignored) { }
            }
        }
        if (cond15) {
            if (mBufferingLogTime != curTs/1000) {
                Log.w(TAG, "Delay data injection. Buffering ...");
                mBufferingLogTime = curTs/1000;
            }
        } else if (!mSession.mHasPausedDecoding) {
            injectData(mReadLen);
        }
        if (mSession.mTimestampOfLastProgressNotify == 0
                || curTs >= mSession.mTimestampOfLastProgressNotify + interval1) {
            notifyProgress();
            notifyCASMetadata(-1);
            mSession.mTimestampOfLastProgressNotify = curTs;
        }
        if (mSession.mTimestampOfLastModifiedTimeCheck == 0
                || curTs >= mSession.mTimestampOfLastModifiedTimeCheck + interval2) {
            checkLastModifiedTime();
            mSession.mTimestampOfLastModifiedTimeCheck = curTs;
        }
    }
    private void handlingSkippingPlayingState() {
        final long curTs = SystemClock.elapsedRealtime();
        final int rate = 10;     // fps
        final boolean cond1 = (mEndTime != 0 && mEndTime-mPlayingTime<EXIT_THRESHOLD);
        final boolean cond2 = mSession.mControllerToExit;
        final boolean cond3 = mSession.mControllerToPause;
        final boolean cond4 = (mSession.mTargetSeekPos != null);
        final boolean cond5 = mSession.mCurrentSpeed != mSession.mTargetSpeed;
        final boolean cond6 = isSmoothPlaySpeed(mSession.mTargetSpeed);
        final boolean cond8 = (mSession.mTargetSpeed == 1.0d);
        final boolean cond9 = !mSession.mRecordingIsUpdatedLately;
        final boolean cond10 = (curTs >= mLastTrickModeTimestamp + 1000/rate);
        final boolean cond13 = mSession.mFatalIOError;
        final boolean cond14 = !mSession.mIsTimeshift;
        mSession.mIsStarting = false;
        mSession.mControllerToStart = false;
        if (cond1 && cond9 && cond14) { // To STOPPING
            mSession.mIsEOS = true;
            mSession.mIsStopping = true;
        } else if (cond2 || cond13) { // To STOPPING
            mSession.mIsStopping = true;
        }
        if (cond5) { // Change speed
            if (cond6) { // To SMOOTH
                mLastTrickModeTimestamp = 0;
                Log.d(TAG, "calling ASPlayer.flushDvr/flush at " + JDvrCommon.getCallerInfo(3));
                mASPlayer.flushDvr();
                mASPlayer.flush();
                mJDvrFile.seek((int)mJDvrFile.getPlayingTime(), false);
                mPendingInputBuffer = null;
                if (cond8) { // To 1.0
                    Log.d(TAG, "calling ASPlayer.setTrickMode(NONE) at " + JDvrCommon.getCallerInfo(3));
                    mASPlayer.setTrickMode(VideoTrickMode.NONE);
                } else { // To other smooth speed
                    Log.d(TAG, "calling ASPlayer.setTrickMode(SMOOTH) at " + JDvrCommon.getCallerInfo(3));
                    mASPlayer.setTrickMode(VideoTrickMode.TRICK_MODE_SMOOTH);
                }
                Log.d(TAG, "calling ASPlayer.startFast(" + mSession.mTargetSpeed + ") at " + JDvrCommon.getCallerInfo(3));
                mASPlayer.startFast((float) mSession.mTargetSpeed);
            } else if (cond3) { // To PAUSED
                Log.d(TAG, "calling ASPlayer.pauseVideoDecoding at " + JDvrCommon.getCallerInfo(3));
                mASPlayer.pauseVideoDecoding();
                mASPlayer.pauseAudioDecoding();
                mSession.mHasPausedDecoding = true;
                mLastTrickModeTimestamp = 0;
                Log.d(TAG, "calling ASPlayer.flushDvr/flush at " + JDvrCommon.getCallerInfo(3));
                mASPlayer.flushDvr();
                mASPlayer.flush();
                mJDvrFile.seek((int)mJDvrFile.getPlayingTime(), true);
                mPendingInputBuffer = null;
            }
            speedTransition();
        }
        if (cond4) { // To seek
            Log.d(TAG, "calling ASPlayer.flushDvr/flush at " + JDvrCommon.getCallerInfo(3));
            mASPlayer.flushDvr();
            mASPlayer.flush();
            mJDvrFile.seek(mSession.mTargetSeekPos * 1000, false);
            mPendingInputBuffer = null;
            mLastTrickModeTimestamp = curTs;
            mLastTrickModeTimeOffset = mSession.mTargetSeekPos * 1000;
            mSession.mTargetSeekPos = null;
            mPlaybackHandler.removeCallbacks(mPtsRunnable);
        }
        if (mPendingInputBuffer != null && mPendingInputBuffer.mBufferSize > 0) {
            injectData(mPendingInputBuffer.mBufferSize);
        } else if (cond10) { // To skip
            if (mLastTrickModeTimestamp == 0) {
                final long playingTime = mJDvrFile.getPlayingTime();
                if (playingTime >= 0) {
                    mLastTrickModeTimeOffset = playingTime;
                }
            }
            mLastTrickModeTimestamp = curTs;
            long newOffset = (int) (mLastTrickModeTimeOffset + mSession.mTargetSpeed * 1000/rate);
            newOffset = Math.min(newOffset,mJDvrFile.getStartTime()+mJDvrFile.duration());
            newOffset = Math.max(newOffset,mJDvrFile.getStartTime());
            mJDvrFile.seek((int)newOffset, true);
            mPendingInputBuffer = null;
            final int iframe_size = mJDvrFile.getIFrameSizeAt((int)newOffset);
            // To avoid inject duplicated I-frames. Assuming different frames are in different size.
            if (iframe_size != mLastIframeSize && iframe_size > 0) {
                injectData(iframe_size);
                mLastIframeSize = iframe_size;
            }
            mLastTrickModeTimeOffset = newOffset;
        }
        if (mSession.mTimestampOfLastProgressNotify == 0
                || curTs >= mSession.mTimestampOfLastProgressNotify + interval1) {
            notifyProgress();
            notifyCASMetadata(-1);
            mSession.mTimestampOfLastProgressNotify = curTs;
        }
        if (mSession.mTimestampOfLastModifiedTimeCheck == 0
                || curTs >= mSession.mTimestampOfLastModifiedTimeCheck + interval2) {
            checkLastModifiedTime();
            mSession.mTimestampOfLastModifiedTimeCheck = curTs;
        }
    }
    private void handlingPausedState() {
        final long curTs = SystemClock.elapsedRealtime();
        mSession.mControllerToPause = false;
        final boolean cond1 = (mEndTime != 0 && mEndTime-mPlayingTime<EXIT_THRESHOLD);
        final boolean cond2 = mSession.mControllerToExit;
        final boolean cond4 = (mSession.mTargetSeekPos != null);
        final boolean cond5 = mSession.mCurrentSpeed != mSession.mTargetSpeed;
        final boolean cond6 = isSmoothPlaySpeed(mSession.mTargetSpeed);
        final boolean cond7 = isSkippingPlaySpeed(mSession.mTargetSpeed);
        final boolean cond8 = (mSession.mTargetSpeed == 1.0d);
        final boolean cond9 = !mSession.mRecordingIsUpdatedLately;
        final boolean cond10 = mSession.mFirstVideoFrameReceived;
        final boolean cond11 = mSession.mFirstAudioFrameReceived;
        final boolean cond12 = !mSession.mHasPausedDecoding;
        final boolean cond14 = !mSession.mIsTimeshift;
        final boolean cond15 = (mJDvrFile.getLastOngoingSeekPosition() != -1);
        if (!mIsAudioOnly && (!cond10 || cond15)) {
            final int len = injectData(mReadLen);
            if (len > 0) {
                Log.d(TAG, "injected " + len + " bytes in PAUSED state");
            }
        }
        if (cond1 && cond9 && cond14) { // To STOPPING
            mSession.mIsEOS = true;
            mSession.mIsStopping = true;
        } else if (cond2) { // To STOPPING
            mSession.mIsStopping = true;
        }
        if (cond5) { // Change speed
            if (cond6) { // To SMOOTH
                if (cond8) { // To 1.0
                    Log.d(TAG, "calling ASPlayer.setTrickMode(NONE) at " + JDvrCommon.getCallerInfo(3));
                    mASPlayer.setTrickMode(VideoTrickMode.NONE);
                } else { // To other smooth speed
                    Log.d(TAG, "calling ASPlayer.setTrickMode(SMOOTH) at " + JDvrCommon.getCallerInfo(3));
                    mASPlayer.setTrickMode(VideoTrickMode.TRICK_MODE_SMOOTH);
                }
                Log.d(TAG, "calling ASPlayer.startFast(" + mSession.mTargetSpeed + ") at " + JDvrCommon.getCallerInfo(3));
                mASPlayer.startFast((float) mSession.mTargetSpeed);
            } else if (cond7) { // To SKIPPING
                Log.d(TAG,"calling ASPlayer.flushDvr/flush at "+JDvrCommon.getCallerInfo(3));
                mASPlayer.flush();
                mASPlayer.flushDvr();
                mJDvrFile.seek((int)mJDvrFile.getPlayingTime(), true);
                mPendingInputBuffer = null;
                Log.d(TAG,"calling ASPlayer.setTrickMode(IONLY_AVSYNC_BYPASS) at "+JDvrCommon.getCallerInfo(3));
                mASPlayer.setTrickMode(VideoTrickMode.TRICK_MODE_IONLY_AVSYNC_BYPASS);
                Log.d(TAG,"calling ASPlayer.startFast(" + mSession.mTargetSpeed + ") at "+JDvrCommon.getCallerInfo(3));
                mASPlayer.startFast((float)mSession.mTargetSpeed); // Should NOT give 1.0f to startFast here
                mLastTrickModeTimestamp = 0;
                mLastTrickModeTimeOffset = 0;
            }
            Log.d(TAG,"calling ASPlayer.resumeVideoDecoding at "+JDvrCommon.getCallerInfo(3));
            mASPlayer.resumeVideoDecoding();
            mASPlayer.resumeAudioDecoding();
            mSession.mHasPausedDecoding = false;
            speedTransition();
        } else if (cond4) { // To seek
            Log.d(TAG,"calling ASPlayer.flushDvr/flush at "+JDvrCommon.getCallerInfo(3));
            mASPlayer.flushDvr();
            mASPlayer.flush();
            mJDvrFile.seek(mSession.mTargetSeekPos*1000, false);
            mPendingInputBuffer = null;
            if (!mIsAudioOnly) {
                Log.d(TAG, "calling ASPlayer.setTrickMode(PAUSE_NEXT) at " + JDvrCommon.getCallerInfo(3));
                mASPlayer.setTrickMode(VideoTrickMode.TRICK_MODE_PAUSE_NEXT);
                Log.d(TAG, "calling ASPlayer.startFast(1.0) at " + JDvrCommon.getCallerInfo(3));
                mASPlayer.startFast(1.0f);
            }
            mSession.mFirstVideoFrameReceived = false;
            mSession.mFirstAudioFrameReceived = false;
            mSession.mTargetSeekPos = null;
            mPlaybackHandler.removeCallbacks(mPtsRunnable);
        } else if ((cond10 || cond11) && cond12) {
            Log.d(TAG,"calling ASPlayer.pauseVideoDecoding at "+JDvrCommon.getCallerInfo(3));
            mASPlayer.pauseVideoDecoding();
            mASPlayer.pauseAudioDecoding();
            mSession.mHasPausedDecoding = true;
        }
        if (mSession.mTimestampOfLastProgressNotify == 0
                || curTs >= mSession.mTimestampOfLastProgressNotify + interval1) {
            notifyProgress();
            notifyCASMetadata(-1);
            mSession.mTimestampOfLastProgressNotify = curTs;
        }
        if (mSession.mTimestampOfLastModifiedTimeCheck == 0
                || curTs >= mSession.mTimestampOfLastModifiedTimeCheck + interval2) {
            checkLastModifiedTime();
            mSession.mTimestampOfLastModifiedTimeCheck = curTs;
        }
    }
    private void handlingStoppingState() {
        mSession.mIsStarting = false;
        mSession.mControllerToStart = false;
        if (mSession.mIsStopping) {
            try { // Consider ASPlayer may have already been released at DTVKit side
                Log.d(TAG, "calling ASPlayer.stopVideoDecoding at " + JDvrCommon.getCallerInfo(3));
                mASPlayer.stopVideoDecoding();
                mASPlayer.stopAudioDecoding();
                Log.d(TAG, "calling ASPlayer.flushDvr at " + JDvrCommon.getCallerInfo(3));
                mASPlayer.flushDvr();
                Message msg = new Message();
                msg.what = JDvrPlayerEvent.NOTIFY_DECODER_STOPPED;
                onJDvrPlayerEvent(msg);
            } catch (NullPointerException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            }
            mSession.mHaveStopped = true;
            if (mSession.mIsEOS) {
                Message msg = new Message();
                msg.what = JDvrPlayerEvent.NOTIFY_EOS;
                onJDvrPlayerEvent(msg);
            }
        }
    }
    private int injectData(int len) {
        if (len <= 0) {
            return 0;
        }
        if (mPendingInputBuffer == null) {
            // Only allow to read new data when there is no pending data.
            if (len > mTsBuf.length) {
                final int newSize = ((len-1)/mTsBufInitialSize+1)*mTsBufInitialSize;
                Log.d(TAG,"TS buffer size changes from "+mTsBuf.length+" to "+newSize);
                mTsBuf = new byte [newSize];
            }
            final int n;
            try {
                n = mJDvrFile.read(mTsBuf,0,len,!mSession.mDTVKitPMTAcquired);
            } catch (IOException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                mSession.mFatalIOError = true;
                return 0;
            }
            mSession.mReachedEOF = (n == -1);
            if (n == 0 || n == -1) {
                return n;
            }
            if (!mSession.mDTVKitPMTAcquired) { // Only inject PSI unless PMT is acquired
                ArrayList<JDvrRecorder.JDvrStreamInfo> streams = new ArrayList<>(mJDvrFile.getStreamsInfoAt(0));
                ArrayList<Integer> avPids = streams.stream().filter(s -> s.type != STREAM_TYPE_OTHER)
                        .mapToInt(JDvrRecorder.JDvrStreamInfo::getPid).boxed().collect(Collectors.toCollection(ArrayList::new));
                IntStream.range(0,n/188).filter(i -> {
                    final int pid = ((mTsBuf[i*188+1]&0x1f)<<8)+(mTsBuf[i*188+2]&0xff);
                    return avPids.contains(pid);
                }).forEach(i -> { mTsBuf[i*188+1]=(byte)0x1f; mTsBuf[i*188+2]=(byte)0xff; });
                Log.d(TAG,"Nullify "+n+" bytes, "+n/188+" packets");
            }
            mPendingInputBuffer = new InputBuffer(mTsBuf, 0, n);
            mBufferSelfEncrypted = false;
        }
        if (mPendingInputBuffer.mBufferSize <= 0) {
            mPendingInputBuffer = null;
            return 0;
        }
        if (mSession.mDTVKitPMTAcquired && mSession.mIsEncryptedRecording && mSession.mEncryptionMode == 3 && !mBufferSelfEncrypted) {
            byte[] buffer = mPendingInputBuffer.mBuffer;
            IntStream.range(0, len / 188).filter(i -> {
                final int start = i*188;
                final int transport_scrambling_control = ((buffer[start+3] & 0xC0) >> 6);
                return transport_scrambling_control > 0; // Only do decryption on scrambled packets
            }).forEach(i -> { // Do decryption
                final int start = i*188;
                final int adaption_field_control = ((buffer[start+3] & 0x30) >> 4);
                final int adaption_field_length = ((adaption_field_control >= 2) ? buffer[start+4]&0xFF : 0);
                final int offset = 4 + adaption_field_length;
                final int length = 184 - adaption_field_length;
                try {
                    byte[] piece = mCipher.cipher().doFinal(buffer, start+offset, length);
                    System.arraycopy(piece, 0, buffer, start+offset, length);
                    buffer[start+3] &= 0x3F;
                } catch (IllegalBlockSizeException | BadPaddingException e) {
                    Log.e(TAG, "Exception at " + JDvrCommon.getCallerInfo(3) + ": " + e);
                }
            });
            mBufferSelfEncrypted = true;
        }
        int n2 = mASPlayer.writeData(mPendingInputBuffer,0);
        //Log.d(TAG,"injectData, ASPlayer.writeData returns: "+n2);
        mDataInjectRecords.add(n2);
        if (n2 == mPendingInputBuffer.mBufferSize) {
            mPendingInputBuffer = null;
        } else if (n2 > 0 && n2 < mPendingInputBuffer.mBufferSize) {
            mPendingInputBuffer.mOffset += n2;
            mPendingInputBuffer.mBufferSize -= n2;
        } else if (n2 < 0) {
            n2 = 0;
        }
        //Log.d(TAG,"injectData, injected "+n2+" bytes, remains:"+(mPendingInputBuffer!=null?mPendingInputBuffer.mBufferSize:0)+" bytes");
        return n2;
    }
    private boolean isSmoothPlaySpeed(double speed) {
        return (speed > 0.0d && speed <= 2.0d);
    }
    private boolean isSkippingPlaySpeed(double speed) {
        return (speed < 0.0d || speed > 2.0d);
    }
    private void speedTransition() {
        Log.d(TAG,"Speed transition: "+mSession.mCurrentSpeed+" => "+mSession.mTargetSpeed
                +" (at "+JDvrCommon.getCallerInfo(4)+")");
        mSession.mCurrentSpeed = mSession.mTargetSpeed;
    }
    private boolean innerSeek(int seconds) {
        Log.d(TAG,"JDvrPlayer.innerSeek to "+seconds+"s");
        mPlaybackHandler.postAtFrontOfQueue(() -> {
            mSession.mTargetSeekPos = seconds;
            mStateMachineRunnable.run();
        });
        return true;
    }
    private void notifyProgress() {
        final long playingTime = mJDvrFile.getPlayingTime();
        if (playingTime == -1) {
            Log.w(TAG,"Failed to get playing time, so skip notifying progress this time");
            return;
        }
        JDvrPlaybackProgress progress = new JDvrPlaybackProgress();
        progress.sessionNumber = mSession.mSessionNumber;
        progress.state = mSession.mState;
        progress.speed = mSession.mCurrentSpeed;
        progress.duration = mJDvrFile.duration();
        progress.startTime = mJDvrFile.getStartTime();
        progress.endTime = mEndTime = progress.startTime + progress.duration;
        progress.currTime = mPlayingTime = playingTime;
        if (progress.state == JDvrPlaybackSession.SKIPPING_PLAYING_STATE && mLastTrickModeTimeOffset == 0) {
            progress.currTime = 0;
        }
        progress.numberOfSegments = mJDvrFile.getNumberOfSegments();
        progress.firstSegmentId = mJDvrFile.getFirstSegmentId();
        progress.lastSegmentId = mJDvrFile.getLastSegmentId();
        progress.currSegmentId = mJDvrFile.getSegmentIdBeingRead();
        Message msg = new Message();
        msg.what = JDvrPlayerEvent.NOTIFY_PROGRESS;
        msg.obj = progress;
        onJDvrPlayerEvent(msg);
    }
    private void notifyCASMetadata(long time) {
        if (!mSession.mIsEncryptedRecording) {
            return;
        }
        final long playingTime = (time < 0) ? mJDvrFile.getPlayingTime() : time;
        if (playingTime == -1) {
            Log.w(TAG,"Failed to get playing time, so skip notifying progress this time");
            return;
        }
        final String metadata = mJDvrFile.getGlobalCASMetaData();
        if (metadata != null && (mLastNotifiedCASMsg == null || !metadata.equals(mLastNotifiedCASMsg.obj))) {
            Message msg = new Message();
            msg.what = JDvrPlayerEvent.NOTIFY_CAS_METADATA;
            msg.arg1 = (int)playingTime;
            msg.obj = metadata;
            Log.d(TAG,"notifyCASMetadata("+time+") playingTime:"+playingTime+", metadata:"+metadata);
            onJDvrPlayerEvent(msg);
            mLastNotifiedCASMsg = msg;
        }
    }
    private void checkLastModifiedTime() {
        String statPath = mJDvrFile.getPathPrefix()+".stat";
        File statFile = new File(statPath);
        final long lastModified = Math.max(statFile.lastModified(),mInfoFromRecorder.getLong("lastModified"));
        final long curTs = SystemClock.elapsedRealtime();
        mLastModifiedRecords.add(new Pair<>(curTs, lastModified));
        mLastModifiedRecords.removeIf(p -> p.first + 3000 <= curTs);
        if (mLastModifiedRecords.size() <= 5) {
            return;
        }
        final boolean isUpdatedLately = !mLastModifiedRecords.stream().allMatch(p -> p.second == lastModified);
        if (isUpdatedLately != mSession.mRecordingIsUpdatedLately) {
            mSession.mTimestampOfDataComing = (isUpdatedLately ? curTs : 0);
            Log.w(TAG,"Data reception "+(isUpdatedLately ? "resumed" : "stopped"));
        }
        mSession.mRecordingIsUpdatedLately = isUpdatedLately;
    }
}
