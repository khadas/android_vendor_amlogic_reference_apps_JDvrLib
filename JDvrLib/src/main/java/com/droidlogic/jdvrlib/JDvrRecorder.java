package com.droidlogic.jdvrlib;

import static com.droidlogic.jdvrlib.JDvrCommon.JDvrStreamType.STREAM_TYPE_OTHER;

import android.media.tv.tuner.Tuner;
import android.media.tv.tuner.dvr.DvrRecorder;
import android.media.tv.tuner.dvr.OnRecordStatusChangedListener;
import android.media.tv.tuner.filter.Filter;
import android.media.tv.tuner.filter.FilterCallback;
import android.media.tv.tuner.filter.FilterConfiguration;
import android.media.tv.tuner.filter.FilterEvent;
import android.media.tv.tuner.filter.RecordSettings;
import android.media.tv.tuner.filter.Settings;
import android.media.tv.tuner.filter.TsFilterConfiguration;
import android.media.tv.tuner.filter.TsRecordEvent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.SystemClock;
import android.util.Log;

import com.droidlogic.jdvrlib.JDvrCommon.*;
import com.droidlogic.jdvrlib.OnJDvrRecorderEventListener.JDvrRecorderEvent;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;

public class JDvrRecorder implements JDvrMessage {
    private static class JDvrRecordingSession {
        public final static int START_STATE    = 0;
        public final static int INITIAL_STATE  = 1;
        public final static int STARTING_STATE = 2;
        public final static int STARTED_STATE  = 3;
        public final static int PAUSED_STATE   = 4;
        public final static int STOPPING_STATE = 5;

        // Recorder State
        private int mState = START_STATE;

        // Statuses

        // About StreamOn
        // null: At initial stage of a recording, JDvrRecorder hasn't received any data yet, but it
        //       needs to wait for a period of time before it concludes STREAM_OFF/NO_DATA status.
        // TRUE: some filtered data are received lately,
        // FALSE: no data receiving for a specific period of time,
        private Boolean mStreamOn = null;
        // Timestamp of last data reception
        private long mTimestampOfLastDataReception = 0;
        // Reference timestamp for deciding STREAM_OFF status. After receiving data, it always
        // equals to mTimestampOfLastDataReception. Before receiving data, it equals to the time
        // at which JDvrRecorder.start is called.
        private long mTimestampForStreamOffReference = 0;
        private long mTimestampOfLastNoDataNotify = 0;
        private long mTimestampOfLastIOErrorNotify = 0;
        private long mTimestampOfLastDiskFullNotify = 0;
        private long mTimestampOfLastProgressNotify = 0;

        // true: if DvrRecorder.start() has just been called,
        // false: otherwise.
        private boolean mIsStarting = false;
        // true: if DvrRecorder.stop() has just been called,
        // false: otherwise.
        private boolean mIsStopping = false;
        // true: if there is not an ongoing recording,
        // false: if there is an ongoing recording.
        private boolean mHaveStopped = true;
        // true: if controller requests to start recording,
        // false: JDvrRecorder has handled the request or has no 'TO_START' request to handle
        private boolean mControllerToStart = false;
        // true: if controller requests to stop recording,
        // false: JDvrRecorder has handled the request or has no 'TO_EXIT' request to handle
        private boolean mControllerToExit = false;
        // true: if controller requests to pause recording and the paused recording hasn't been
        //       resumed by controller,
        // false: otherwise.
        private boolean mControllerToPause = false;
        // true: if there are PID changes and filters haven't be updated to reflect the changes.
        // false: if there is not any PID change or those changes have already taken effect.
        private boolean mPidChanged = false;
        private boolean mFatalIOError = false;
        private boolean mHaveSentIOErrorNotify = false;
        private boolean mDiskFull = false;
        private boolean mHaveSentDiskFullNotify = false;
        private boolean mFilesReady = false;
        private final ArrayList<JDvrStreamInfo> mStreams = new ArrayList<>();
        private final ArrayList<JDvrStreamInfo> mStreamsPending = new ArrayList<>();
        private final ArrayList<TsRecordEvent> mTsDataToProcess = new ArrayList<>();

        private final int mSessionNumber;

        public JDvrRecordingSession() {
            mSessionNumber = JDvrCommon.generateSessionNumber();
        }
        public int getSessionNumber() {
            return mSessionNumber;
        }
    }
    public static class JDvrRecordingStatus {
        public final static int CONTROLLER_STATUS_TO_START  = 0x100;
        public final static int CONTROLLER_STATUS_TO_PAUSE  = 0x101;
        public final static int CONTROLLER_STATUS_TO_EXIT   = 0x102;
        public final static int STREAM_STATUS_PID_CHANGED   = 0x103;
        public final static int CAS_STATUS_PVR_METADATA     = 0x110;
        public final static int PLAYER_STATUS_UP            = 0x111;
        public final static int PLAYER_STATUS_DOWN          = 0x112;
        public final static int STORAGE_STATUS_MEDIA_EJECT  = 0x113;
    }
    public static class JDvrStreamInfo {
        public final int pid;
        public final int type;  // JDvrStreamType
        public final int format;    // JDvrVideoFormat or JDvrAudioFormat
        public int flags;
        public static final int TO_BE_ADDED =       1 << 0;
        public static final int TO_BE_REMOVED =     1 << 1;
        public static final int FILTER_IS_RUNNING = 1 << 2;
        public static final int ACQUIRING_PTS =     1 << 3;
        public static final int TO_ACQUIRE_PTS =    1 << 4;

        public JDvrStreamInfo(int _pid, int _type, int _format) {
            pid = _pid;
            type = _type;
            format = _format;
            flags = 0;
        }
        public JDvrStreamInfo(int _pid, int _type, int _format, int _flags) {
            pid = _pid;
            type = _type;
            format = _format;
            flags = _flags;
        }

        @Override
        public String toString() {
            return "{" + "\"pid\":" + pid + ", \"type\":" + type + ", \"format\":" + format + "}";
        }
        public String toString2() {
            String flagsStr = String.format(Locale.US,"%5s", Integer.toBinaryString(flags)).replace(' ', '0');
            return "{pid:"+pid+",type:"+type+",format:"+format+",flags:"+flagsStr+"}";
        }
        public int toBeRemoved() {
            return (flags & TO_BE_REMOVED) > 0 ? 0 : 1;
        }
        public int getPid() {
            return pid;
        }
    }
    public static class JDvrRecordingProgress {
        public int sessionNumber;
        public int state;
        public long duration;   // in ms
        public long startTime;  // in ms
        public long endTime;    // in ms
        public int numberOfSegments;
        public int firstSegmentId;
        public int lastSegmentId;
        public long size;
        @Override
        public String toString() {
            return "{" +
                    "\"sessionNumber\":" + sessionNumber +
                    ", \"state\":" + state +
                    ", \"duration\":" + duration +
                    ", \"startTime\":" + startTime +
                    ", \"endTime\":" + endTime +
                    ", \"numberOfSegments\":" + numberOfSegments +
                    ", \"firstSegmentId\":" + firstSegmentId +
                    ", \"lastSegmentId\":" + lastSegmentId +
                    ", \"size\":" + size +
                    '}';
        }
    }

    // Stream status will be OFF when not receiving any data for this period of time.
    final static private int timeout1 = 5000;   // in ms
    // NO_DATA_ERROR message will be notified when staying in PAUSED state and not receiving any
    // data for this period of time.
    final static private int timeout2 = 10000;   // in ms
    // The minimum time interval for NO_DATA_ERROR messages
    final static private int interval1 = 10000;   // in ms
    // The minimum time interval for IO_ERROR/DISK_FULL_ERROR messages
    final static private int interval2 = 10000;   // in ms
    // The minimum time interval for PROGRESS messages
    final static private int interval3 = 1000;   // in ms

    // Member Variables
    private final JDvrRecordingSession mSession = new JDvrRecordingSession();
    private final String TAG = getLogTAG();
    private final Tuner mTuner;
    private DvrRecorder mDvrRecorder = null;
    private final JDvrRecorderSettings mSettings;
    private final HashMap<Integer,Filter> mFilters = new HashMap<>();
    private final HandlerThread mRecordingThread = new HandlerThread("JDvrRecorder task");
    private final Executor mListenerExecutor;
    private final OnJDvrRecorderEventListener mListener;
    private final Object mOnJDvrRecorderEventLock = new Object();
    private final Handler mRecordingHandler;
    private JDvrFile mJDvrFile;
    private TsRecordEvent mBeginPosEvent = null;
    private long mTotalEvtReceived = 0;
    private long mTotalEvtWritten = 0;
    private String mServiceKey;
    private JDvrMessage mCounterpartJDvrPlayer;
    private JDvrCipher mCipher = null;
    private byte [] mTsBuf = new byte [1880*1024];

    private final Runnable mStateMachineRunnable = new Runnable() {
        @Override
        public void run() {
            // Before post, remove any state machine runnable in the queue.
            mRecordingHandler.removeCallbacks(this);
            // Schedule it to run 100ms/10ms later which will result in a loop execution of state machine runnable.
            try {
                final long delay = (mSession.mState == JDvrRecordingSession.STARTED_STATE || mSession.mState == JDvrRecordingSession.PAUSED_STATE) ? 100L : 10L;
                mRecordingHandler.postDelayed(this, delay);
            } catch (IllegalStateException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                e.printStackTrace();
                return;
            }

            updateState();

            // Rules for this function and sub handling*State functions:
            // 1. Call Tuner APIs
            // 2. Update status
            // 3. Do *NOT* change state
            { // Update "STREAM_ON" status
                final long curTs = SystemClock.elapsedRealtime();
                final boolean cond1 = (curTs-mSession.mTimestampOfLastDataReception < timeout1);
                final boolean cond2 = (mSession.mTimestampForStreamOffReference != 0);
                final boolean cond3 = (curTs-mSession.mTimestampForStreamOffReference >= timeout1);
                if (cond1 && (mSession.mStreamOn != Boolean.TRUE)) {
                    mSession.mStreamOn = Boolean.TRUE;
                    Message msg = new Message();
                    msg.what = JDvrRecorderEvent.NOTIFY_DEBUG_MSG;
                    msg.obj = "STREAM_ON";
                    onJDvrRecorderEvent(msg);
                    Log.i(TAG,"STREAM_ON");
                } else if (cond2 && cond3 && (mSession.mStreamOn != Boolean.FALSE)) {
                    mSession.mStreamOn = Boolean.FALSE;
                    Message msg = new Message();
                    msg.what = JDvrRecorderEvent.NOTIFY_DEBUG_MSG;
                    msg.obj = "STREAM_OFF";
                    onJDvrRecorderEvent(msg);
                    Log.i(TAG,"STREAM_OFF");
                }
            }
            if (mSession.mState == JDvrRecordingSession.START_STATE) {
                handlingStartState();
            } else if (mSession.mState == JDvrRecordingSession.INITIAL_STATE) {
                handlingInitialState();
            } else if (mSession.mState == JDvrRecordingSession.STARTING_STATE) {
                handlingStartingState();
            } else if (mSession.mState == JDvrRecordingSession.STARTED_STATE) {
                handlingStartedState();
            } else if (mSession.mState == JDvrRecordingSession.PAUSED_STATE) {
                handlingPausedState();
            } else if (mSession.mState == JDvrRecordingSession.STOPPING_STATE) {
                handlingStoppingState();
            }
        }
    };
    private final Handler.Callback mRecordingCallback = message -> {
        //Log.d(TAG, "JDvrRecorder receives message, what:" + message.what);
        // Rules:
        // 1. Update status
        // 2. Do *NOT* update state
        // 3. Do *NOT* call Tuner APIs
        if (message.what == JDvrRecordingStatus.STREAM_STATUS_PID_CHANGED) {
            mSession.mStreamsPending.add((JDvrStreamInfo) message.obj);
            mSession.mPidChanged = true;
        } else if (message.what == JDvrRecordingStatus.CONTROLLER_STATUS_TO_START) {
            if (mSession.mState == JDvrRecordingSession.STARTED_STATE || mSession.mState == JDvrRecordingSession.STARTING_STATE) {
                Log.w(TAG, "Just ignore TO_START command as recording is already in STARTING/STARTED state");
                return true;
            }
            if (isCmdInProgress()) {
                Log.w(TAG, "Just ignore this command as another command is in progress");
                return true;
            }
            mSession.mControllerToStart = true;
            mSession.mTimestampForStreamOffReference = SystemClock.elapsedRealtime();
        } else if (message.what == JDvrRecordingStatus.CONTROLLER_STATUS_TO_EXIT) {
            if (isCmdInProgress()) {
                Log.w(TAG, "Just ignore this command as another command is in progress");
                return true;
            }
            mSession.mControllerToExit = true;
        } else if (message.what == JDvrRecordingStatus.CONTROLLER_STATUS_TO_PAUSE) {
            if (isCmdInProgress()) {
                Log.w(TAG, "Just ignore this command as another command is in progress");
                return true;
            } else if (mSession.mState != JDvrRecordingSession.STARTED_STATE) {
                Log.w(TAG, "Just ignore TO_PAUSE command as recording is NOT in STARTED state");
                return true;
            }
            mSession.mControllerToPause = true;
        } else if (message.what == JDvrRecordingStatus.CAS_STATUS_PVR_METADATA) {
            Log.d(TAG,"CAS_STATUS_PVR_METADATA is received. message:"+message.obj.toString()+", len:"+message.arg2);
            if (mJDvrFile != null) {
                mJDvrFile.updateCASMetaData(message.obj.toString());
            }
        } else if (message.what == JDvrRecordingStatus.PLAYER_STATUS_UP) {
            Log.d(TAG,"PLAYER_STATUS_UP is received");
            mCounterpartJDvrPlayer = JDvrMessageServiceLocator.getCounterpart(mServiceKey);
        } else if (message.what == JDvrRecordingStatus.PLAYER_STATUS_DOWN) {
            Log.d(TAG,"PLAYER_STATUS_DOWN is received");
            mCounterpartJDvrPlayer = null;
        } else if (message.what == JDvrRecordingStatus.STORAGE_STATUS_MEDIA_EJECT) {
            Log.d(TAG,"STORAGE_STATUS_MEDIA_EJECT is received");
            mSession.mFatalIOError = true;
        }
        mStateMachineRunnable.run();
        return false;
    };
    private final Executor mRecorderExecutor = new Executor() {
        public void execute(Runnable r) {
            if (!mRecordingHandler.post(r)) {
                Log.w(TAG, "Recorder Handler is shutting down");
            }
        }
    };
    private final FilterCallback mFilterCallback = new FilterCallback() {
        @Override
        public void onFilterEvent(Filter filter, FilterEvent[] filterEvents) {
            for (FilterEvent event : filterEvents) {
                if (event instanceof TsRecordEvent && ((TsRecordEvent) event).getPts() != -1) {
                    TsRecordEvent recordEvent = (TsRecordEvent) event;
                    mSession.mTimestampOfLastDataReception = SystemClock.elapsedRealtime();
                    mSession.mTimestampForStreamOffReference = mSession.mTimestampOfLastDataReception;
                    mSession.mTsDataToProcess.add(recordEvent);
                    mTotalEvtReceived += 1;
                    if (mTotalEvtReceived == 1) {
                        Message msg = new Message();
                        msg.what = JDvrRecorderEvent.NOTIFY_DATA_COMING;
                        onJDvrRecorderEvent(msg);
                        mStateMachineRunnable.run();
                    }
                    //Log.d(TAG,"TsRecordEvent pid:"+recordEvent.getPacketId()+", offset:"+recordEvent.getDataLength()+", pts:"+recordEvent.getPts()+", sc:"+String.format("0x%08x",recordEvent.getScIndexMask()));
                }
            }
        }

        @Override
        public void onFilterStatusChanged(Filter filter, int i) {
            //Log.d(TAG, "onFilterStatusChanged i:"+i);
        }
    };
    private final OnRecordStatusChangedListener mRecordStatusChangedListener = (status) -> {
        if (status == Filter.STATUS_DATA_READY) {
            Log.d(TAG, "onRecordStatusChanged status: STATUS_DATA_READY");
        } else if (status == Filter.STATUS_OVERFLOW) {
            Log.e(TAG, "onRecordStatusChanged status: STATUS_OVERFLOW");
            mSession.mFatalIOError = true;
        } else if (status == Filter.STATUS_HIGH_WATER) {
            Log.w(TAG, "onRecordStatusChanged status: STATUS_HIGH_WATER");
        }
    };
    private void updateState() {
        // Rules:
        // 1. Check status but do *NOT* update status
        // 2. Update state
        // 3. Do *NOT* call Tuner APIs
        int prevState = mSession.mState;
        if (mSession.mState == JDvrRecordingSession.START_STATE) {
            final boolean cond1 = (mDvrRecorder != null);
            if (cond1) {
                mSession.mState = JDvrRecordingSession.INITIAL_STATE;
                Log.i(TAG,"State transition: START => INITIAL");
            }
        } else if (mSession.mState == JDvrRecordingSession.INITIAL_STATE) {
            final boolean cond1 = mSession.mIsStarting;
            final boolean cond2 = mSession.mFatalIOError;
            if (cond1) {
                mSession.mState = JDvrRecordingSession.STARTING_STATE;
                Log.i(TAG,"State transition: INITIAL => STARTING");
            } else if (cond2) {
                mSession.mState = JDvrRecordingSession.STOPPING_STATE;
                Log.i(TAG, "State transition: INITIAL => STOPPING");
            }
        } else if (mSession.mState == JDvrRecordingSession.STARTING_STATE) {
            final boolean cond1 = (mSession.mStreamOn == Boolean.TRUE);
            final boolean cond2 = (mSession.mStreamOn == Boolean.FALSE);
            final boolean cond3 = mSession.mFilesReady;
            final boolean cond4 = mSession.mFatalIOError;
            final boolean cond5 = mSession.mControllerToExit;
            if (cond1 && cond3) {
                mSession.mState = JDvrRecordingSession.STARTED_STATE;
                Log.i(TAG, "State transition: STARTING => STARTED");
            } else if (cond2 && cond3) {
                mSession.mState = JDvrRecordingSession.PAUSED_STATE;
                Log.i(TAG, "State transition: STARTING => PAUSED");
            } else if (cond4 || cond5) {
                mSession.mState = JDvrRecordingSession.STOPPING_STATE;
                Log.i(TAG, "State transition: STARTING => STOPPING");
            }
        } else if (mSession.mState == JDvrRecordingSession.STARTED_STATE) {
            final boolean cond1 = mSession.mIsStopping;
            final boolean cond2 = (mSession.mStreamOn == Boolean.FALSE);
            final boolean cond3 = mSession.mControllerToPause;
            final boolean cond5 = mSession.mDiskFull;
            final boolean cond6 = mSession.mFatalIOError;
            if (cond1 || cond6) {
                Log.i(TAG,"State transition: STARTED => STOPPING");
                mSession.mState = JDvrRecordingSession.STOPPING_STATE;
            } else if (cond2 || cond3 || cond5) {
                Log.i(TAG,"State transition: STARTED => PAUSED");
                mSession.mState = JDvrRecordingSession.PAUSED_STATE;
            }
        } else if (mSession.mState == JDvrRecordingSession.STOPPING_STATE) {
            final boolean cond1 = mSession.mHaveStopped;
            final boolean cond2 = (mFilters.size() == 0);
            if (cond1 && cond2) {
                Log.i(TAG,"State transition: STOPPING => INITIAL");
                mSession.mState = JDvrRecordingSession.INITIAL_STATE;
            }
        } else if (mSession.mState == JDvrRecordingSession.PAUSED_STATE) {
            final boolean cond1 = (mSession.mStreamOn == Boolean.TRUE);
            final boolean cond2 = !mSession.mControllerToPause;
            final boolean cond4 = mSession.mControllerToExit;
            final boolean cond5 = !mSession.mDiskFull;
            final boolean cond6 = mSession.mFatalIOError;
            if (cond1 && cond2 && cond5) {
                Log.i(TAG,"State transition: PAUSED => STARTED");
                mSession.mState = JDvrRecordingSession.STARTED_STATE;
            } else if (cond4 || cond6) {
                Log.i(TAG,"State transition: PAUSED => STOPPING");
                mSession.mState = JDvrRecordingSession.STOPPING_STATE;
            }
        }
        // Notify state changing to listener
        if (prevState != mSession.mState) {
            Message msg = new Message();
            if (mSession.mState == JDvrRecordingSession.INITIAL_STATE) {
                msg.what = JDvrRecorderEvent.NOTIFY_INITIAL_STATE;
            } else if (mSession.mState == JDvrRecordingSession.STARTING_STATE) {
                msg.what = JDvrRecorderEvent.NOTIFY_STARTING_STATE;
            } else if (mSession.mState == JDvrRecordingSession.STARTED_STATE) {
                msg.what = JDvrRecorderEvent.NOTIFY_STARTED_STATE;
                JDvrCleanupThread.getInstance().notifyRecordingStarted(
                        mJDvrFile.getPathPrefix(),
                        mJDvrFile.isTimeshift()
                                ? JDvrCleanupThread.RECORD_TYPE_TIMESHIFT
                                : JDvrCleanupThread.RECORD_TYPE_NORMAL);
            } else if (mSession.mState == JDvrRecordingSession.STOPPING_STATE) {
                JDvrCleanupThread.getInstance().notifyRecordingStopped(
                        mJDvrFile.getPathPrefix());
                final boolean cond4 = mSession.mFatalIOError;
                final boolean cond5 = mSession.mControllerToExit;
                msg.what = JDvrRecorderEvent.NOTIFY_STOPPING_STATE;
                msg.arg1 = (cond5 ? 1 : 0) + (cond4 ? 2 : 0);
            } else if (mSession.mState == JDvrRecordingSession.PAUSED_STATE) {
                msg.what = JDvrRecorderEvent.NOTIFY_PAUSED_STATE;
            } else {
                Log.e(TAG,"Invalid state value: " + mSession.mState);
                return;
            }
            onJDvrRecorderEvent(msg);
        }
    }
    private void handlingStartState() {
        JDvrSegment.setMaxSegmentSize(mSettings.segmentSize);
        if (mTuner == null) {
            Log.e(TAG, "Tuner is invalid");
            return;
        }
        Log.i(TAG, "RecorderBufferSize given is "+mSettings.recorderBufferSize);
        if (mDvrRecorder == null) {
            Log.d(TAG,"calling Tuner.openDvrRecorder() at "+JDvrCommon.getCallerInfo(3));
            mDvrRecorder = mTuner.openDvrRecorder(
                    mSettings.recorderBufferSize,
                    mRecorderExecutor,
                    mRecordStatusChangedListener);
        }
        if (mDvrRecorder == null) {
            Log.e(TAG, "Failed to openDvrRecorder");
            return;
        }
        mDvrRecorder.configure(mSettings.getDvrSettings());
    }
    private void handlingInitialState() {
        if (mSession.mControllerToStart && !mSession.mIsStarting) {
            Log.d(TAG,"calling DvrRecorder.start() at "+JDvrCommon.getCallerInfo(3));
            int result = mDvrRecorder.start();
            if (result == Tuner.RESULT_SUCCESS) {
                mSession.mIsStarting = true;
                mSession.mHaveStopped = false;
            } else {
                Log.e(TAG, "DvrRecorder.start() fails. return value: "+result);
                Message msg = new Message();
                msg.what = JDvrRecorderEvent.NOTIFY_IO_ERROR;
                msg.arg1 = 2;   // which means DvrRecorder.start() failure
                onJDvrRecorderEvent(msg);
                mSession.mFatalIOError = true;
                mSession.mControllerToStart = false;
            }
        }
        if (mSession.mControllerToExit || mSession.mFatalIOError) {
            mRecordingThread.quitSafely();
            JDvrMessageServiceLocator.unregisterService(TAG+","+mJDvrFile.getPathPrefix());
            mJDvrFile = null;
            mSession.mControllerToExit = false;
            mSession.mFatalIOError = false;
        }
    }
    private void handlingStartingState() {
        final long curTs = SystemClock.elapsedRealtime();
        if (mSession.mPidChanged) {
            handlingPidChanges();
        }
        try {
            processComingRecorderData();
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
            mSession.mFatalIOError = true;
            mSession.mTimestampOfLastIOErrorNotify = curTs;
            mSession.mHaveSentIOErrorNotify = false;
            return;
        }
        mSession.mFilesReady = (mJDvrFile.duration()>0);
        if (mSession.mFilesReady) {
            mJDvrFile.dumpSegments();
            mSession.mControllerToStart = false;
        }
    }
    private void handlingStartedState() {
        final long curTs = SystemClock.elapsedRealtime();
        if (mSession.mControllerToExit) {
            mSession.mIsStopping = true;
            return;
        }
        try {
            processComingRecorderData();
        } catch (IOException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
            e.printStackTrace();
            mSession.mFatalIOError = true;
            mSession.mTimestampOfLastIOErrorNotify = curTs;
            mSession.mHaveSentIOErrorNotify = false;
            return;
        }
        if (mSession.mTimestampOfLastProgressNotify == 0
                || curTs >= mSession.mTimestampOfLastProgressNotify + interval3) {
            notifyProgress();
            mSession.mTimestampOfLastProgressNotify = curTs;
        }
        if (mSession.mPidChanged) {
            handlingPidChanges();
        }
    }
    private void handlingStoppingState() {
        if (mSession.mControllerToExit || mSession.mFatalIOError) {
            if (mSession.mIsStarting) {
                Log.d(TAG, "calling DvrRecorder.stop() at " + JDvrCommon.getCallerInfo(3));
                int result = mDvrRecorder.stop();
                if (result != Tuner.RESULT_SUCCESS) {
                    Log.e(TAG, "DvrRecorder.stop() fails. return value: " + result);
                }
                mSession.mIsStarting = false;
            }
            mFilters.forEach((pid,filter) -> {
                try {
                    Log.d(TAG,"calling Filter.stop() for pid "+pid+" at "+JDvrCommon.getCallerInfo(3));
                    if (filter.stop() != Tuner.RESULT_SUCCESS) {
                        Log.e(TAG, "Filter.stop() on PID " + pid + " fails.");
                    }
                } catch (IllegalStateException e) {
                    Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                    e.printStackTrace();
                }
                Log.d(TAG,"calling Filter.close() for pid "+pid+" at "+JDvrCommon.getCallerInfo(3));
                filter.close();
            });
            mFilters.clear();
            try {
                Log.d(TAG,"calling DvrRecorder.close() at "+JDvrCommon.getCallerInfo(3));
                mDvrRecorder.close();
            } catch (IllegalStateException e) {
                Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                e.printStackTrace();
            }
            mSession.mHaveStopped = true;
            // Here it resets the timestamp in order to speed up STREAM_OFF
            mSession.mTimestampOfLastDataReception = 0;
            mSession.mStreamOn = null;
            mSession.mTimestampForStreamOffReference = 0;
        }
    }
    private void handlingPausedState() {
        final int size = mSession.mTsDataToProcess.size();
        if (size > 0) {
            if (mBeginPosEvent == null) {
                mBeginPosEvent = mSession.mTsDataToProcess.get(0);
            }
            TsRecordEvent endPosEvent = mSession.mTsDataToProcess.get(size-1);
            final int len = (int)(endPosEvent.getDataLength() - mBeginPosEvent.getDataLength());
            mBeginPosEvent = endPosEvent;
            if (len > 0) {
                byte[] buffer = new byte[len];
                mDvrRecorder.write(buffer, 0, len);
                mTotalEvtWritten += size;
                // In Paused state, it just discards coming data, so there is no further handling of the data
            }
        }
        mSession.mTsDataToProcess.clear();
        if (mSession.mControllerToStart) {
            mSession.mControllerToPause = false;
            mSession.mControllerToStart = false;
        }
        if (mSession.mPidChanged) {
            handlingPidChanges();
        }
        final long curTs = SystemClock.elapsedRealtime();
        final boolean cond1 = (curTs - mSession.mTimestampOfLastDataReception > timeout1 + timeout2);
        final boolean cond2 = (curTs - mSession.mTimestampOfLastNoDataNotify > interval1);
        final boolean cond3 = mSession.mFatalIOError;
        final boolean cond4 = (curTs - mSession.mTimestampOfLastIOErrorNotify > interval2);
        final boolean cond5 = mSession.mDiskFull;
        final boolean cond6 = (curTs - mSession.mTimestampOfLastDiskFullNotify > interval2);
        if (cond1 && cond2) {
            Message msg = new Message();
            msg.what = JDvrRecorderEvent.NOTIFY_NO_DATA_ERROR;
            onJDvrRecorderEvent(msg);
            mSession.mTimestampOfLastNoDataNotify = curTs;
        }
        if (cond3) {
            if (!mSession.mHaveSentIOErrorNotify) {
                Message msg = new Message();
                msg.what = JDvrRecorderEvent.NOTIFY_IO_ERROR;
                msg.arg1 = 1;
                onJDvrRecorderEvent(msg);
                mSession.mHaveSentIOErrorNotify = true;
            }
            if (cond4) {
                mSession.mFatalIOError = false;
            }
        }
        if (cond5) {
            if (!mSession.mHaveSentDiskFullNotify) {
                Message msg = new Message();
                msg.what = JDvrRecorderEvent.NOTIFY_DISK_FULL_ERROR;
                onJDvrRecorderEvent(msg);
                mSession.mTimestampOfLastDiskFullNotify = curTs;
                mSession.mHaveSentDiskFullNotify = true;
            } else if (cond6) {
                mSession.mHaveSentDiskFullNotify = false;
            }
        }
    }
    private void handlingPidChanges() {
        if (!mSession.mPidChanged) {
            Log.w(TAG,"Trying to handle PID changes but status variable mPidChanged indicates there is no change");
            return;
        }
        mSession.mStreamsPending.sort(Comparator.comparing(JDvrStreamInfo::toBeRemoved));
        Log.d(TAG,"StreamPending before: "+(mSession.mStreamsPending.size()>0 ? mSession.mStreamsPending.stream().map(JDvrStreamInfo::toString2).collect(Collectors.joining(", ")) : "null"));
        Log.d(TAG,"Streams before: "+(mSession.mStreams.size()>0 ? mSession.mStreams.stream().map(JDvrStreamInfo::toString2).collect(Collectors.joining(", ")) : "null"));
        // 1. Add new PIDs and adjust flags
        mSession.mStreamsPending.forEach(stream -> {
            if ((stream.flags & JDvrStreamInfo.TO_BE_ADDED) != 0) {
                JDvrStreamInfo stream2 = mSession.mStreams.stream().filter(s -> (s.pid == stream.pid && (s.flags & JDvrStreamInfo.TO_BE_REMOVED) == 0))
                        .findFirst().orElse(null);
                if (stream2 == null) {
                    mSession.mStreams.add(stream);
                } else {
                    Log.w(TAG,"Trying to add a stream which is already existing, pid:"+stream.pid);
                }
            } else if ((stream.flags & JDvrStreamInfo.TO_BE_REMOVED) != 0) {
                JDvrStreamInfo stream3 = mSession.mStreams.stream().filter(s -> (s.pid == stream.pid))
                        .findFirst().orElse(null);
                if (stream3 != null) {
                    stream3.flags |= JDvrStreamInfo.TO_BE_REMOVED;
                } else {
                    Log.w(TAG,"Trying to remove a non-existent stream, pid:"+stream.pid);
                }
            }
        });
        // 2. Determine a stream for retrieving PTS
        JDvrStreamInfo stream4 = mSession.mStreams.stream().filter(s -> (s.type == JDvrStreamType.STREAM_TYPE_VIDEO && (s.flags & JDvrStreamInfo.TO_BE_REMOVED) == 0))
                .findFirst().orElse(null);
        if (stream4 != null) {
            stream4.flags |= JDvrStreamInfo.TO_ACQUIRE_PTS;
        } else {
            JDvrStreamInfo stream5 = mSession.mStreams.stream().filter(s -> (s.type == JDvrStreamType.STREAM_TYPE_AUDIO && (s.flags & JDvrStreamInfo.TO_BE_REMOVED) == 0))
                    .findFirst().orElse(null);
            if (stream5 != null) {
                stream5.flags |= JDvrStreamInfo.TO_ACQUIRE_PTS;
            } else {
                Log.w(TAG,"Cannot find out any video/audio stream for acquiring PTS");
            }
        }
        // 3. Fulfill the above changes
        mSession.mStreams.forEach(stream -> {
            boolean cond1 = (stream.flags & JDvrStreamInfo.TO_BE_ADDED) > 0;
            final boolean cond2 = (stream.flags & JDvrStreamInfo.TO_BE_REMOVED) > 0;
            boolean cond3 = (stream.flags & JDvrStreamInfo.FILTER_IS_RUNNING) > 0;
            boolean cond4 = (stream.flags & JDvrStreamInfo.ACQUIRING_PTS) > 0;
            final boolean cond5 = (stream.flags & JDvrStreamInfo.TO_ACQUIRE_PTS) > 0;
            if (cond2 || (cond4 && !cond5)) {
                if (!cond3) {
                    Log.w(TAG,"the filter pid:"+stream.pid+" is supposed to be running, but actually it is not in running state");
                }
                Filter f = mFilters.remove(stream.pid);
                if (f == null) {
                    Log.e(TAG, "The filter to remove is invalid");
                    return;
                }
                Log.d(TAG,"calling DvrRecorder.detachFilter() for pid "+stream.pid+" at "+JDvrCommon.getCallerInfo(3));
                mDvrRecorder.detachFilter(f);
                try {
                    Log.d(TAG,"calling Filter.stop() for pid "+stream.pid+" at "+JDvrCommon.getCallerInfo(3));
                    int result = f.stop();
                    if (result != Tuner.RESULT_SUCCESS) {
                        Log.e(TAG, "Filter.stop() fails. return value: "+result);
                    }
                    Log.d(TAG,"calling Filter.close() for pid "+stream.pid+" at "+JDvrCommon.getCallerInfo(3));
                    f.close();
                } catch (Exception e) {
                    Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                    e.printStackTrace();
                }
                stream.flags &= ~(JDvrStreamInfo.FILTER_IS_RUNNING | JDvrStreamInfo.ACQUIRING_PTS);
                cond3 = false;
                cond4 = false;
                if (!cond2) {
                    stream.flags |= JDvrStreamInfo.TO_BE_ADDED;
                    cond1 = true;
                }
                if (cond2) {
                    Log.i(TAG,"removed & stopped a PES filter on pid "+stream.pid+" due to removeStream call");
                } else {
                    Log.i(TAG,"removed & stopped a PES filter on pid "+stream.pid+" due to PTS adjustment");
                }
            }
            if (cond1 || (!cond2 && !cond4 && cond5)) {
                if (cond3) {
                    Log.w(TAG,"the filter pid:"+stream.pid+" is supposed to be not running, but actually it is in running state");
                }
                Log.d(TAG,"calling Tuner.openFilter() for pid "+stream.pid+" at "+JDvrCommon.getCallerInfo(3));
                Filter f = mTuner.openFilter(
                        Filter.TYPE_TS,
                        Filter.SUBTYPE_RECORD,
                        mSettings.filterBufferSize,
                        mRecorderExecutor,
                        mFilterCallback);
                if (f == null) {
                    Log.e(TAG, "Failed to openFilter");
                    return;
                }
                int flags = 0;
                int flags2 = 0;
                if (cond5) {
                    if (stream.type == JDvrStreamType.STREAM_TYPE_VIDEO) {
                        flags |= RecordSettings.TS_INDEX_PAYLOAD_UNIT_START_INDICATOR;
                        if (stream.format == JDvrVideoFormat.VIDEO_FORMAT_MPEG2 || stream.format == JDvrVideoFormat.VIDEO_FORMAT_MPEG1) {
                            flags2 |= RecordSettings.SC_INDEX_I_FRAME;
                        } else if (stream.format == JDvrVideoFormat.VIDEO_FORMAT_H264) {
                            flags2 |= RecordSettings.SC_INDEX_I_SLICE;
                        } else if (stream.format == JDvrVideoFormat.VIDEO_FORMAT_HEVC) {
                            flags2 |= RecordSettings.SC_HEVC_INDEX_SLICE_IDR_W_RADL | RecordSettings.SC_HEVC_INDEX_SLICE_TRAIL_CRA;
                        }
                    } else if (stream.type == JDvrStreamType.STREAM_TYPE_AUDIO) {
                        flags |= RecordSettings.TS_INDEX_PAYLOAD_UNIT_START_INDICATOR;
                        flags |= RecordSettings.MPT_INDEX_AUDIO;
                    }
                }
                RecordSettings.Builder builder = RecordSettings.builder(Filter.TYPE_TS);
                builder.setTsIndexMask(flags);
                builder.setScIndexMask(flags2);
                if (cond5 && stream.type == JDvrStreamType.STREAM_TYPE_VIDEO) {
                    if (stream.format == JDvrVideoFormat.VIDEO_FORMAT_MPEG2 || stream.format == JDvrVideoFormat.VIDEO_FORMAT_MPEG1) {
                        builder.setScIndexType(RecordSettings.INDEX_TYPE_SC);
                    } else if (stream.format == JDvrVideoFormat.VIDEO_FORMAT_H264) {
                        builder.setScIndexType(RecordSettings.INDEX_TYPE_SC_AVC);
                    } else if (stream.format == JDvrVideoFormat.VIDEO_FORMAT_HEVC) {
                        builder.setScIndexType(RecordSettings.INDEX_TYPE_SC_HEVC);
                    }
                }
                Settings recordSettings = builder.build();
                FilterConfiguration filterConfig = TsFilterConfiguration
                        .builder()
                        .setTpid(stream.pid)
                        .setSettings(recordSettings)
                        .build();
                Log.d(TAG,"calling Filter.configure() for pid "+stream.pid+" at "+JDvrCommon.getCallerInfo(3));
                f.configure(filterConfig);
                Log.d(TAG,"calling DvrRecorder.attachFilter() for pid "+stream.pid+" at "+JDvrCommon.getCallerInfo(3));
                mDvrRecorder.attachFilter(f);
                mFilters.put(stream.pid,f);
                if (mSession.mState == JDvrRecordingSession.STARTING_STATE ||
                    mSession.mState == JDvrRecordingSession.STARTED_STATE ||
                    mSession.mState == JDvrRecordingSession.PAUSED_STATE) {
                    Log.d(TAG,"calling Filter.start() for pid "+stream.pid+" at "+JDvrCommon.getCallerInfo(3));
                    f.start();
                    stream.flags |= JDvrStreamInfo.FILTER_IS_RUNNING;
                }
                stream.flags &= ~JDvrStreamInfo.TO_BE_ADDED;
                if (cond5) {
                    stream.flags |= JDvrStreamInfo.ACQUIRING_PTS;
                }
                if (cond1) {
                    Log.i(TAG,"added & started a PES filter on pid "+stream.pid+" due to addStream call");
                } else {
                    Log.i(TAG,"added & started a PES filter on pid "+stream.pid+" due to PTS adjustment");
                }
            }
            stream.flags &= ~JDvrStreamInfo.TO_ACQUIRE_PTS;
        });
        mSession.mStreams.removeIf(stream -> ((stream.flags & JDvrStreamInfo.TO_BE_REMOVED) > 0));
        mSession.mStreamsPending.clear();
        mJDvrFile.updateRecordingStreams(mSession.mStreams);
        mSession.mPidChanged = false;
        Log.d(TAG,"Streams after: "+(mSession.mStreams.size()>0 ? mSession.mStreams.stream().map(JDvrStreamInfo::toString2).collect(Collectors.joining(", ")) : "null"));
    }

    // Public APIs
    /**
     * Constructs a JDvrRecorder instance.
     * It results in the running of recording thread and corresponding state machine.
     *
     * @param tuner A Tuner instance.
     * @param file A JDvrFile instance.
     * @param settings A JDvrSettings instance.
     * @param executor An Executor instance that executes submitted Runnable tasks.
     * @param listener An OnJDvrRecorderEventListener instance for receiving JDvrRecorder notifications.
     */
    public JDvrRecorder(Tuner tuner, JDvrFile file, JDvrRecorderSettings settings,
                        Executor executor, OnJDvrRecorderEventListener listener) {
        Log.d(TAG,"JDvrLibAPI JDvrRecorder.ctor "+file.getPathPrefix());
        mTuner = tuner;
        mJDvrFile = file;
        JDvrCleanupThread cleanup = JDvrCleanupThread.getInstance();
        cleanup.start();
        String pathPrefix = file.getPathPrefix();
        int sep1 = pathPrefix.lastIndexOf('/');
        if (sep1 > 0) {
            int sep2 = pathPrefix.substring(0, sep1).lastIndexOf('/');
            if (sep2 > 0) {
                cleanup.setBaseRecordingsDir(pathPrefix.substring(0, sep2));
            }
        }
        mSettings = (settings == null) ? new JDvrRecorderSettings() : settings;
        mJDvrFile.configDrm(settings.dvrEncrypting,settings.dvrEncMode,settings.dvrBlockSize);
        synchronized (mOnJDvrRecorderEventLock) {
            mListenerExecutor = ((executor != null) ? executor : mRecorderExecutor);
            mListener = ((listener != null) ? listener : new JNIJDvrRecorderListener(this));
        }
        mRecordingThread.start();
        mRecordingHandler = new Handler(mRecordingThread.getLooper(), mRecordingCallback);
        mServiceKey = TAG+","+mJDvrFile.getPathPrefix();
        JDvrMessageServiceLocator.registerService(mServiceKey,this);
        if (mSettings.dvrEncrypting && mSettings.dvrEncMode == 3) {
            try {
                mCipher = new JDvrCipher(Cipher.ENCRYPT_MODE);
            } catch (Exception e) {
                Log.e(TAG, "Failed to create JDvrCipher, e:" + e);
            }
        }
        mRecordingHandler.post(mStateMachineRunnable);
    }
    /**
     * Add a stream to be recorded.
     * The design supports adding a stream to recording on the fly.
     *
     * @param pid the packet id of the stream
     * @param stream_type the JDvrLib stream type(i.e. JDvrStreamType) of the stream.
     * @param format the JDvrLib stream format(i.e. JDvrVideoFormat/JDvrAudioFormat) of the stream.
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean addStream (int pid, int stream_type, int format) {
        Log.d(TAG, "JDvrLibAPI JDvrRecorder.addStream pid:"+pid+", type:"+stream_type+", format:"+format);
        if (mDvrRecorder == null) {
            Log.e(TAG, "addStream: DvrRecorder is invalid");
            return false;
        }
        Message msg = new Message();
        msg.what = JDvrRecordingStatus.STREAM_STATUS_PID_CHANGED;
        msg.obj = new JDvrStreamInfo(pid,stream_type,format,JDvrStreamInfo.TO_BE_ADDED);
        mRecordingHandler.sendMessage(msg);
        return true;
    }
    /**
     * Remove a stream being recorded.
     * The design supports removing a stream from recording on the fly.
     *
     * @param pid the packet id of the stream.
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean removeStream(int pid) {
        Log.d(TAG, "JDvrLibAPI JDvrRecorder.removeStream pid:"+pid);
        if (mDvrRecorder == null) {
            Log.e(TAG, "removeStream: DvrRecorder is invalid");
            return false;
        }
        Message msg = new Message();
        msg.what = JDvrRecordingStatus.STREAM_STATUS_PID_CHANGED;
        msg.obj = new JDvrStreamInfo(pid,-1,-1,JDvrStreamInfo.TO_BE_REMOVED);
        mRecordingHandler.sendMessage(msg);
        return true;
    }
    /**
     * Start a recording or resume a paused recording.
     *
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean start () {
        Log.d(TAG, "JDvrLibAPI JDvrRecorder.start");
        if (mDvrRecorder == null) {
            Log.e(TAG, "start: DvrRecorder is invalid");
            return false;
        }
        mRecordingHandler.sendMessage(
                mRecordingHandler.obtainMessage(JDvrRecordingStatus.CONTROLLER_STATUS_TO_START,null));
        return true;
    }
    /**
     * Stop the recording.
     *
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean stop () {
        Log.d(TAG, "JDvrLibAPI JDvrRecorder.stop");
        final long ts1 = SystemClock.elapsedRealtime();
        if (mRecordingThread.isAlive()) {
            mRecordingHandler.postAtFrontOfQueue(() -> mSession.mControllerToExit = true);
        }
        try {
            mRecordingThread.join(30*1000);
        } catch (InterruptedException e) {
            Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
        }
        final long diff = SystemClock.elapsedRealtime() - ts1;
        if (diff >= 1000) {
            Log.w(TAG, "JDvrRecorder.stop took too long time " + diff + "ms");
        } else {
            Log.d(TAG, "JDvrRecorder.stop took " + diff + "ms");
        }
        return !mRecordingThread.isAlive();
    }
    /**
     * Pause the recording.
     *
     * @return true if operation is successful, or false if there is any problem.
     */
    public boolean pause () {
        Log.d(TAG, "JDvrLibAPI JDvrRecorder.pause");
        if (mDvrRecorder == null) {
            Log.e(TAG, "pause: DvrRecorder is invalid");
            return false;
        }
        mRecordingHandler.sendMessage(
                mRecordingHandler.obtainMessage(JDvrRecordingStatus.CONTROLLER_STATUS_TO_PAUSE,null));
        return true;
    }
    /**
     * Send a message to recorder.
     *
     * @param msg the message to be sent.
     * @return true if operation is successful, or false if there is any problem.
     */
    @Override
    public boolean sendMessage (final Message msg) {
        Log.d(TAG, "JDvrLibAPI JDvrRecorder.sendMessage what:"+msg.what+", arg1:"+msg.arg1+", arg2:"+msg.arg2);
        mRecordingHandler.sendMessage(msg);
        return true;
    }

    // Private APIs
    private String getLogTAG() {
        return getClass().getSimpleName()+"#"+mSession.getSessionNumber();
    }
    // Private functions
    private void onJDvrRecorderEvent(final Message msg) {
        if (mListenerExecutor != null && mListener != null) {
            mListenerExecutor.execute(() -> {
                synchronized (mOnJDvrRecorderEventLock) {
                    mListener.onJDvrRecorderEvent(msg);
                }
            });
        }
    }
    private boolean isCmdInProgress() {
        return mSession.mControllerToStart || mSession.mControllerToExit;
    }
    private void notifyProgress() {
        JDvrRecordingProgress progress = new JDvrRecordingProgress();
        progress.sessionNumber = mSession.mSessionNumber;
        progress.state = mSession.mState;
        progress.duration = mJDvrFile.duration();
        progress.startTime = mJDvrFile.getStartTime();
        progress.endTime = progress.startTime + progress.duration;
        progress.numberOfSegments = mJDvrFile.getNumberOfSegments();
        progress.firstSegmentId = mJDvrFile.getFirstSegmentId();
        progress.lastSegmentId = mJDvrFile.getLastSegmentId();
        progress.size = mJDvrFile.size();
        Message msg = new Message();
        msg.what = JDvrRecorderEvent.NOTIFY_PROGRESS;
        msg.obj = progress;
        onJDvrRecorderEvent(msg);
    }
    private void processComingRecorderData() throws IOException {
        final long curTs = SystemClock.elapsedRealtime();
        final ArrayList<TsRecordEvent> arr = mSession.mTsDataToProcess;
        if (arr.size() <= 0) {
            return;
        }
        if (mBeginPosEvent == null) {
            mBeginPosEvent = arr.get(0);
            final int len = (int)mBeginPosEvent.getDataLength();
            if (len>0) {
                Log.w(TAG,"discard "+len+" bytes data");
                byte[] buffer = (len <= mTsBuf.length) ? mTsBuf : new byte[len];
                mDvrRecorder.write(buffer,0,len);
            }
            arr.subList(0,1).clear();
            return;
        }
        final boolean is_iframe = mBeginPosEvent.getScIndexMask()>0;
        TsRecordEvent endPosEvent;
        if (is_iframe) {
            endPosEvent = arr.get(0);
        } else {
            TsRecordEvent evt = arr.stream().filter(e -> e.getScIndexMask()>0).findFirst().orElse(null);
            endPosEvent = arr.get((evt == null) ? arr.size()-1 : arr.indexOf(evt));
        }
        final int idx1 = arr.indexOf(endPosEvent);
        final int len = (int) (endPosEvent.getDataLength() - mBeginPosEvent.getDataLength());
        byte[] buffer = (len <= mTsBuf.length) ? mTsBuf : new byte[len];
        final int sum = (int)mDvrRecorder.write(buffer, 0, len);
        mTotalEvtWritten += (idx1+1);
        if (sum > 0 && !mSession.mFatalIOError) {
            if (mSettings.dvrEncrypting && mSettings.dvrEncMode == 3) {
                ArrayList<Integer> avPids = mSession.mStreams.stream().filter(s -> s.type != STREAM_TYPE_OTHER)
                        .mapToInt(JDvrStreamInfo::getPid).boxed().collect(Collectors.toCollection(ArrayList::new));
                IntStream.range(0, sum / 188).filter(i -> {
                    final int start = i*188;
                    final int transport_scrambling_control = ((buffer[start+3]&0xC0)>>6);
                    if (transport_scrambling_control != 0) {  // Only do encryption on clear packets
                        return false;
                    }
                    final int payload_unit_start_indicator = ((buffer[start+1]&0x40)>>6);
                    if (payload_unit_start_indicator != 1) {
                        return false;
                    }
                    final int pid = ((buffer[start+1]&0x1f)<<8)+(buffer[start+2]&0xff);
                    return avPids.contains(pid);
                }).forEach(i -> {
                    final int start = i*188;
                    final byte byte4 = buffer[start+3];
                    final int adaption_field_control = ((byte4&0x30)>>4);
                    final int adaption_field_length = ((adaption_field_control >= 2) ? buffer[start+4]&0xFF : 0);
                    final int offset = 4 + adaption_field_length;
                    final int length = 184 - adaption_field_length;
                    try {
                        byte[] piece = mCipher.cipher().doFinal(buffer, start+offset, length);
                        System.arraycopy(piece, 0, buffer, start+offset, length);
                        buffer[start+3] |= 0xC0;
                    } catch (IllegalBlockSizeException | BadPaddingException e) {
                        Log.e(TAG, "Exception at "+JDvrCommon.getCallerInfo(3)+": " + e);
                    }
                });
            }
            final long pts = mBeginPosEvent.getPts();
            ArrayList<Long> ptsArr = Stream.concat(Stream.of(mBeginPosEvent.getPts()),arr.subList(0,arr.indexOf(endPosEvent)+1).stream().map(TsRecordEvent::getPts))
                    .collect(Collectors.toCollection(ArrayList::new));
            final long duration = IntStream.range(1,ptsArr.size()).map(i -> {
                final int diff = (int) ((ptsArr.get(i)-ptsArr.get(i-1))/90);     // in ms
                return Math.abs(diff) <= 1000 ? diff : 0;        // ignore any pts gap greater than 1000ms
            }).sum();
            mJDvrFile.write(buffer, 0, sum, pts, duration, is_iframe);
            final long ts2 = SystemClock.elapsedRealtime();
            final long diff = ts2 - curTs;
            Log.d(TAG,"processed "+(arr.indexOf(endPosEvent)+1)+" TsRecordEvent, took "+diff+" ms, data len:"+len+" bytes, is_iframe:"+is_iframe+", pts:"+pts);
            Bundle bundle = new Bundle();
            bundle.putLong("lastModified",ts2);
            bundle.putString("listContent", mJDvrFile.getListContent());
            bundle.putInt("firstSegmentId",mJDvrFile.getFirstSegmentId());
            bundle.putInt("lastSegmentId",mJDvrFile.getLastSegmentId());
            //Log.d(TAG, "total event received: "+mTotalEvtReceived+", written: "+mTotalEvtWritten);
            if (mCounterpartJDvrPlayer != null) {
                Message msg = new Message();
                msg.what = JDvrPlayer.JDvrPlaybackStatus.RECORDER_STATUS_FILE_MODIFIED;
                msg.obj = bundle;
                mCounterpartJDvrPlayer.sendMessage(msg);
            }
        }
        arr.subList(0,arr.indexOf(endPosEvent)+1).clear();
        mBeginPosEvent = endPosEvent;
        if (mSession.mTimestampOfLastProgressNotify == 0
                || curTs >= mSession.mTimestampOfLastProgressNotify + interval3) {
            notifyProgress();
            mSession.mTimestampOfLastProgressNotify = curTs;
        }
    }
}
