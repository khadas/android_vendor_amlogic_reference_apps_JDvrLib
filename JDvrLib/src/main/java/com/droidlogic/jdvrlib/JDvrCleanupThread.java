/* SPDX-License-Identifier: Apache-2.0 */
/*
* Copyright (C) 2026 Amlogic, Inc. All rights reserved.
*
* Description:
*/

package com.droidlogic.jdvrlib;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class JDvrCleanupThread {
    private static final String TAG = JDvrCleanupThread.class.getSimpleName();

    public static final int RECORD_TYPE_NORMAL   = 0;
    public static final int RECORD_TYPE_TIMESHIFT = 1;

    private static final int MSG_CLEANUP            = 1;
    private static final int MSG_ADD_RECORDING       = 2;
    private static final int MSG_SCAN                = 3;
    private static final int MSG_RECORDING_START     = 4;
    private static final int MSG_RECORDING_STOP      = 5;
    private static final int MSG_QUIT                = 6;
    private static final int MSG_PLAYBACK_START      = 7;
    private static final int MSG_PLAYBACK_STOP       = 8;

    private static final long INTERVAL_LOW  = 10_000L;
    private static final long INTERVAL_HIGH = 1_000L;
    private static final long INITIAL_DELAY_MS = 10_000L;
    private static final int DEFAULT_SEGMENTS_PER_CYCLE = 1;

    private static volatile JDvrCleanupThread sInstance = null;
    private static final Object sLock = new Object();

    private HandlerThread mHandlerThread;
    private Handler mHandler;

    private int mSegmentsPerCycle = DEFAULT_SEGMENTS_PER_CYCLE;
    private String mBaseRecordingsDir = "";

    // Per-recording folders: list of recording directory names (base names, not full paths).
    // A recording is "queued" when its .stat is gone; all its segment files are collected
    // into mPendingSegments during scan or addRecordingForCleanup.
    private final HashSet<String> mQueuedRecordings = new HashSet<>();

    // Flat sorted queue of individual .ts file paths to delete (ascending by name/number).
    // Built once per recording, consumed from front by doCleanup.
    private final ArrayList<String> mPendingSegments = new ArrayList<>();
    // Dedup set for mPendingSegments (avoids re-adding same file after re-collection).
    private final HashSet<String> mPendingSegmentSet = new HashSet<>();

    // Active sessions keyed by full pathPrefix
    private final HashMap<String,Integer> mActiveRecordings = new HashMap<>();
    private final HashMap<String,Integer> mActivePlaybacks = new HashMap<>();
    // Short-names of active recordings (for SCAN which only knows short names)
    private final HashSet<String> mActiveRecShortNames = new HashSet<>();
    private final HashSet<String> mActivePlayShortNames = new HashSet<>();
    private final ArrayList<String> mDeferredCleanups = new ArrayList<>();

    private static final Pattern sSegmentFilePattern = Pattern.compile("^(.+?)-(\\d+)\\.ts$");

    private JDvrCleanupThread() { }

    public static JDvrCleanupThread getInstance() {
        if (sInstance == null) {
            synchronized (sLock) {
                if (sInstance == null) {
                    sInstance = new JDvrCleanupThread();
                }
            }
        }
        return sInstance;
    }

    // ── Lifecycle ──

    public void start() {
        synchronized (sLock) {
            if (mHandlerThread != null && mHandlerThread.isAlive()) {
                Log.i(TAG, "SKIP start — already running");
                return;
            }
            if (mHandler != null) {
                Log.i(TAG, "RESTART cleanup (was pending quit)");
                mHandler.removeMessages(MSG_QUIT);
                mHandler.sendEmptyMessageDelayed(MSG_CLEANUP, getInterval());
                return;
            }
            mHandlerThread = new HandlerThread("JDvrCleanup");
            mHandlerThread.start();
            mHandler = new Handler(mHandlerThread.getLooper(), this::onHandleMessage);
            mHandler.sendEmptyMessageDelayed(MSG_CLEANUP, INITIAL_DELAY_MS);
            mHandler.sendEmptyMessageDelayed(MSG_SCAN, INITIAL_DELAY_MS);
            Log.i(TAG, "START cleanup thread (scan+cleanup deferred " + INITIAL_DELAY_MS + "ms)");
        }
    }

    public void stop() {
        synchronized (sLock) {
            if (mHandlerThread != null) {
                int pending = mPendingSegments.size();
                int defers  = mDeferredCleanups.size();
                mHandler.removeCallbacksAndMessages(null);
                mHandlerThread.quitSafely();
                mHandlerThread = null;
                mHandler = null;
                mActiveRecordings.clear();
                mActivePlaybacks.clear();
                mActiveRecShortNames.clear();
                mActivePlayShortNames.clear();
                mPendingSegmentSet.clear();
                mDeferredCleanups.clear();
                Log.i(TAG, "STOP (pending=" + pending + " segments, " + defers + " deferred)");
            }
        }
    }

    // ── Configuration ──

    public void setBaseRecordingsDir(String dir) { mBaseRecordingsDir = dir; }
    public void setSegmentsPerCycle(int count)   { mSegmentsPerCycle = Math.max(1, count); }

    // ── External API ──

    /** Queue a normal recording's remaining segment files for cleanup. */
    public void addRecordingForCleanup(String recordingDir) {
        if (recordingDir == null || recordingDir.isEmpty()) return;
        if (mHandler == null) {
            Log.w(TAG, "Cleanup thread not running");
            return;
        }
        mHandler.removeMessages(MSG_QUIT);
        mHandler.obtainMessage(MSG_ADD_RECORDING, recordingDir).sendToTarget();
        if (!mHandler.hasMessages(MSG_CLEANUP))
            mHandler.sendEmptyMessageDelayed(MSG_CLEANUP, getInterval());
    }

    /** Schedule a timeshift recording for deferred cleanup. */
    public void addTimeshiftForCleanup(String recordingDir) {
        addRecordingForCleanup(recordingDir);
    }

    /** Extract the short recording folder name from a full pathPrefix. */
    private static String recordingName(String pathPrefix) {
        int sep = pathPrefix.lastIndexOf('/');
        return (sep >= 0) ? pathPrefix.substring(sep + 1) : pathPrefix;
    }

    /** Compare two digit-only segment filenames by their numeric value. */
    private static int compareDigitFilenames(String a, String b) {
        int na = 0, nb = 0, i = 0;
        while (i < a.length() && Character.isDigit(a.charAt(i)))
            na = na * 10 + (a.charAt(i++) - '0');
        i = 0;
        while (i < b.length() && Character.isDigit(b.charAt(i)))
            nb = nb * 10 + (b.charAt(i++) - '0');
        return Integer.compare(na, nb);
    }

    /** Notify that a recording has started. */
    public void notifyRecordingStarted(String recordingDir, int type) {
        if (mHandler == null || recordingDir == null) return;
        Message msg = mHandler.obtainMessage(MSG_RECORDING_START);
        msg.obj = recordingDir;
        msg.arg1 = type;
        msg.sendToTarget();
    }

    /** Notify that a recording has stopped. */
    public void notifyRecordingStopped(String recordingDir) {
        if (mHandler == null || recordingDir == null) return;
        mHandler.obtainMessage(MSG_RECORDING_STOP, recordingDir).sendToTarget();
    }

    /** Notify that playback of a recording has started. */
    public void notifyPlaybackStarted(String recordingDir, int type) {
        if (mHandler == null || recordingDir == null) return;
        Message msg = mHandler.obtainMessage(MSG_PLAYBACK_START);
        msg.obj = recordingDir;
        msg.arg1 = type;
        msg.sendToTarget();
    }

    /** Notify that playback of a recording has stopped. */
    public void notifyPlaybackStopped(String recordingDir) {
        if (mHandler == null || recordingDir == null) return;
        mHandler.obtainMessage(MSG_PLAYBACK_STOP, recordingDir).sendToTarget();
    }

    // ── Message handler ──

    private boolean onHandleMessage(Message msg) {
        switch (msg.what) {
            case MSG_CLEANUP:
                doCleanup();
                if (!mPendingSegments.isEmpty()) {
                    long next = getInterval();
                    mHandler.sendEmptyMessageDelayed(MSG_CLEANUP, next);
                    if (next == INTERVAL_HIGH)
                        Log.d(TAG, "CLEANUP next in " + next + "ms (no concurrent recording)");
                } else {
                    mHandler.sendEmptyMessageDelayed(MSG_QUIT, 2000L);
                    Log.d(TAG, "CLEANUP queue empty, scheduling QUIT in 2s");
                }
                return true;

            case MSG_ADD_RECORDING:
                handleAddRecording((String) msg.obj);
                scheduleCleanupIfNeeded();
                return true;

            case MSG_SCAN:
                scanForOrphanedRecordings();
                scheduleCleanupIfNeeded();
                return true;

            case MSG_RECORDING_START:
                mActiveRecordings.put((String) msg.obj, msg.arg1);
                mActiveRecShortNames.add(recordingName((String) msg.obj));
                Log.i(TAG, "REC START " + recordingName((String) msg.obj) + " type="
                        + typeName(msg.arg1) + " (recordings=" + mActiveRecordings.size() + ")");
                return true;
            case MSG_RECORDING_STOP: {
                String dir = (String) msg.obj;
                Integer type = mActiveRecordings.remove(dir);
                mActiveRecShortNames.remove(recordingName(dir));
                Log.i(TAG, "REC STOP  " + recordingName(dir)
                        + " (recordings=" + mActiveRecordings.size() + ")");
                afterSessionStop(dir, type != null ? type : -1);
                return true;
            }
            case MSG_PLAYBACK_START:
                mActivePlaybacks.put((String) msg.obj, msg.arg1);
                mActivePlayShortNames.add(recordingName((String) msg.obj));
                Log.i(TAG, "PLAY START " + recordingName((String) msg.obj) + " type="
                        + typeName(msg.arg1) + " (playbacks=" + mActivePlaybacks.size() + ")");
                return true;
            case MSG_PLAYBACK_STOP: {
                String dir = (String) msg.obj;
                Integer type = mActivePlaybacks.remove(dir);
                mActivePlayShortNames.remove(recordingName(dir));
                Log.i(TAG, "PLAY STOP  " + recordingName(dir)
                        + " (playbacks=" + mActivePlaybacks.size() + ")");
                afterSessionStop(dir, type != null ? type : -1);
                return true;
            }
            case MSG_QUIT:
                boolean canQuit = mPendingSegments.isEmpty()
                        && mActiveRecordings.isEmpty()
                        && mActivePlaybacks.isEmpty()
                        && mActiveRecShortNames.isEmpty()
                        && mActivePlayShortNames.isEmpty()
                        && mDeferredCleanups.isEmpty();
                if (canQuit) {
                    Log.i(TAG, "QUIT — all done");
                    synchronized (sLock) {
                        if (mHandlerThread != null) {
                            mHandler.removeCallbacksAndMessages(null);
                            mHandlerThread.quitSafely();
                            mHandlerThread = null;
                            mHandler = null;
                        }
                    }
                }
                return true;
        }
        return false;
    }

    private boolean isSessionActive(String recordingDir) {
        return mActiveRecordings.containsKey(recordingDir)
                || mActivePlaybacks.containsKey(recordingDir)
                || mActiveRecShortNames.contains(recordingDir)
                || mActivePlayShortNames.contains(recordingDir);
    }

    /** Restart the cleanup loop if there are pending files and no cleanup is scheduled. */
    private void scheduleCleanupIfNeeded() {
        if (!mPendingSegments.isEmpty() && !mHandler.hasMessages(MSG_CLEANUP)) {
            mHandler.sendEmptyMessageDelayed(MSG_CLEANUP, getInterval());
            Log.d(TAG, "Restarted cleanup loop (" + mPendingSegments.size() + " pending)");
        }
    }

    private long getInterval() {
        return mActiveRecordings.isEmpty() ? INTERVAL_HIGH : INTERVAL_LOW;
    }

    private static String typeName(int type) {
        return (type == RECORD_TYPE_TIMESHIFT) ? "timeshift" : "normal";
    }

    // ── Queue management ──

    /** Collect orphaned .ts files into mPendingSegments. */
    private void collectSegments(String id) {
        String shortName = id.contains("/") ? recordingName(id) : id;
        if (mQueuedRecordings.contains(shortName)) return;

        String folderPath = id.contains("/")
                ? id.substring(0, id.lastIndexOf('/'))   // parent of pathPrefix
                : mBaseRecordingsDir + "/" + id;
        File folder = new File(folderPath);
        if (!folder.isDirectory()) {
            Log.w(TAG, "SKIP collect " + shortName + " (folder not found: " + folderPath + ")");
            return;
        }
        File[] tsFiles = folder.listFiles((f, fn) ->
                fn.startsWith(shortName + "-") && fn.endsWith(".ts"));
        if (tsFiles == null || tsFiles.length == 0) {
            Log.d(TAG, "SKIP collect " + shortName + " (no " + shortName + "-*.ts files)");
            return;
        }
        Arrays.sort(tsFiles, (a, b) -> compareDigitFilenames(a.getName(), b.getName()));
        String firstSeg = tsFiles[0].getName();
        String lastSeg  = tsFiles[tsFiles.length - 1].getName();
        for (File f : tsFiles) {
            mPendingSegments.add(f.getAbsolutePath());
        }
        mQueuedRecordings.add(shortName);
        Log.i(TAG, "ENQUEUE " + shortName + "  segments=" + tsFiles.length
                + "  [" + firstSeg + " .. " + lastSeg + "]"
                + "  (total pending=" + mPendingSegments.size() + ")");
    }

    private void handleAddRecording(String recordingDir) {
        if (isSessionActive(recordingDir)) {
            if (!mDeferredCleanups.contains(recordingDir)) {
                mDeferredCleanups.add(recordingDir);
                Log.i(TAG, "DEFER " + recordingName(recordingDir) + " (recording="
                        + mActiveRecordings.containsKey(recordingDir)
                        + ", playback=" + mActivePlaybacks.containsKey(recordingDir) + ")");
            }
            return;
        }
        collectSegments(recordingDir);
    }

    /** After a session stops, flush deferred cleanup and auto-enqueue timeshift. */
    private void afterSessionStop(String recordingDir, int sessionType) {
        // Try to flush an explicitly deferred cleanup first
        if (!isSessionActive(recordingDir) && mDeferredCleanups.contains(recordingDir)) {
            mDeferredCleanups.remove(recordingDir);
            Log.i(TAG, "FLUSH " + recordingName(recordingDir) + " (all sessions ended)");
            collectSegments(recordingDir);
            return;
        }
        // Auto-enqueue timeshift when BOTH recording & playback ended
        if (sessionType == RECORD_TYPE_TIMESHIFT && !isSessionActive(recordingDir)) {
            String name = recordingName(recordingDir);
            // Allow re-collection even if SCAN already queued some orphaned tails
            mQueuedRecordings.remove(name);
            Log.i(TAG, "AUTO timeshift cleanup " + name + " (all sessions ended)");
            collectSegments(recordingDir);
        }
    }

    // ── MSG_CLEANUP: delete from front of queue ──

    /** Pop and delete up to mSegmentsPerCycle .ts files from the front of the queue. */
    private void doCleanup() {
        final int batch = Math.min(mSegmentsPerCycle, mPendingSegments.size());
        if (batch == 0) return;

        final HashSet<String> touchedFolders = new HashSet<>();
        for (int i = 0; i < batch; i++) {
            String tsPath = mPendingSegments.remove(0);
            mPendingSegmentSet.remove(tsPath);
            touchedFolders.add(new File(tsPath).getParent());
            File tsFile = new File(tsPath);
            boolean tsOk = tsFile.delete();
            if (tsOk) {
                String idxPath = tsPath.replace(".ts", ".idx");
                File idxFile = new File(idxPath);
                if (idxFile.isFile()) idxFile.delete();
                String baseName = tsFile.getName().replace(".ts", "");
                Log.i(TAG, "DEL " + baseName + "  (" + mPendingSegments.size() + " remaining)");
            } else {
                Log.w(TAG, "DEL fail " + tsFile.getName());
            }
        }
        for (String folderPath : touchedFolders) {
            File folder = new File(folderPath);
            if (!folder.isDirectory()) continue;
            // No .ts files left → remove folder and any leftover .idx/.lock files
            String[] tsLeft = folder.list((f, n) -> n.endsWith(".ts"));
            if (tsLeft == null || tsLeft.length == 0) {
                File[] leftovers = folder.listFiles();
                if (leftovers != null) {
                    for (File f : leftovers) f.delete();
                }
                if (folder.delete()) {
                    mQueuedRecordings.remove(folder.getName());
                    Log.i(TAG, "RMDIR " + folder.getName() + " (all .ts deleted)");
                }
            }
        }
    }

    // ── MSG_SCAN: power-outage recovery ──

    private void scanForOrphanedRecordings() {
        if (mBaseRecordingsDir == null || mBaseRecordingsDir.isEmpty()) {
            Log.w(TAG, "SCAN skip — mBaseRecordingsDir not set");
            return;
        }
        File base = new File(mBaseRecordingsDir);
        if (!base.isDirectory()) {
            Log.w(TAG, "SCAN skip — " + mBaseRecordingsDir + " not found");
            return;
        }
        File[] dirs = base.listFiles(File::isDirectory);
        if (dirs == null || dirs.length == 0) {
            Log.d(TAG, "SCAN — no subdirectories in " + mBaseRecordingsDir);
            return;
        }
        Log.i(TAG, "SCAN start — " + dirs.length + " subdirectories");

        for (File dir : dirs) {
            final String dirName = dir.getName();
            File statFile = new File(dir, dirName + ".stat");

            // Enumerate .ts files inside the recording folder
            File[] allTs = dir.listFiles((f, name) -> name.endsWith(".ts"));
            if (allTs == null || allTs.length == 0) {
                if (!statFile.isFile() && !mQueuedRecordings.contains(dirName)) {
                    mQueuedRecordings.add(dirName);
                    Log.i(TAG, "SCAN " + dirName + " -> ENQUEUE (empty folder, .stat missing)");
                }
                continue;
            }

            String recName = null;
            ArrayList<String> matchedFiles = new ArrayList<>();
            ArrayList<Integer> ids = new ArrayList<>();
            for (File f : allTs) {
                Matcher m = sSegmentFilePattern.matcher(f.getName());
                if (!m.matches()) continue;
                String name = m.group(1);
                if (recName == null) recName = name;
                if (!name.equals(recName)) continue;
                matchedFiles.add(f.getAbsolutePath());
                ids.add(Integer.parseInt(m.group(2)));
            }
            if (ids.size() < 2) continue;
            if (mQueuedRecordings.contains(recName)) continue;

            // Sort matched files by segment number for group analysis
            Integer[] sortIdx = new Integer[ids.size()];
            for (int i = 0; i < ids.size(); i++) sortIdx[i] = i;
            Arrays.sort(sortIdx, Comparator.comparingInt(i -> ids.get(i)));
            ArrayList<String> sortedPaths = new ArrayList<>();
            ArrayList<Integer> sortedIds = new ArrayList<>();
            for (int i : sortIdx) {
                sortedPaths.add(matchedFiles.get(i));
                sortedIds.add(ids.get(i));
            }

            boolean active = isSessionActive(recName);

            // ── timeshif folder ── if not running, queue all.
            if (dirName.equals("timeshif")) {
                if (!active) {
                    enqueueTsFiles(sortedPaths, sortedIds, recName);
                    Log.i(TAG, "SCAN " + recName + " -> ENQUEUE (timeshif, not running)  segs="
                            + sortedIds.get(0) + ".." + sortedIds.get(sortedIds.size()-1));
                } else {
                    // Active timeshif: check for orphaned tails (gaps) only
                    int[] idArr = sortedIds.stream().mapToInt(Integer::intValue).toArray();
                    ArrayList<int[]> groups = groupContinuous(idArr);
                    if (groups.size() > 1) {
                        int offset = groups.get(0).length;
                        for (int g = 1; g < groups.size(); g++) {
                            int gLen = groups.get(g).length;
                            enqueueTsFiles(new ArrayList<>(sortedPaths.subList(offset, offset + gLen)),
                                    new ArrayList<>(sortedIds.subList(offset, offset + gLen)), recName);
                            Log.i(TAG, "SCAN " + recName + " -> ENQUEUE orphaned  segs="
                                    + sortedIds.get(offset) + ".." + sortedIds.get(offset + gLen - 1));
                            offset += gLen;
                        }
                    }
                }
                continue;
            }

            // ── Normal recording ──
            boolean head0 = sortedIds.contains(0);
            boolean head1 = sortedIds.contains(1);
            boolean head2 = sortedIds.contains(2);
            boolean hasStat = statFile.isFile();
            boolean hasList = new File(dir, recName + ".list").isFile();
            boolean headMissing = !head0 && !head1 && !head2 && !hasStat && !hasList;

            if (headMissing) {
                if (!active) {
                    enqueueTsFiles(sortedPaths, sortedIds, recName);
                    Log.i(TAG, "SCAN " + recName + " -> ENQUEUE (head missing, deleted)  segs="
                            + sortedIds.get(0) + ".." + sortedIds.get(sortedIds.size()-1));
                }
                continue;
            }
            // Head exists -> recording intact.  Check orphaned tails (gaps).
            int[] idArr = sortedIds.stream().mapToInt(Integer::intValue).toArray();
            ArrayList<int[]> groups = groupContinuous(idArr);
            if (groups.size() <= 1) continue;

            int offset = groups.get(0).length;
            for (int g = 1; g < groups.size(); g++) {
                int gLen = groups.get(g).length;
                enqueueTsFiles(new ArrayList<>(sortedPaths.subList(offset, offset + gLen)),
                        new ArrayList<>(sortedIds.subList(offset, offset + gLen)), recName);
                Log.i(TAG, "SCAN " + recName + " -> ENQUEUE orphaned  segs="
                        + sortedIds.get(offset) + ".." + sortedIds.get(offset + gLen - 1));
                offset += gLen;
            }
        }
        Log.i(TAG, "SCAN done — pending=" + mPendingSegments.size()
                + ", dirs=" + mQueuedRecordings.size());
    }

    private void enqueueTsFiles(ArrayList<String> paths, ArrayList<Integer> ids, String shortName) {
        if (mQueuedRecordings.contains(shortName)) return;
        Integer[] idx = new Integer[ids.size()];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        Arrays.sort(idx, Comparator.comparingInt(a -> ids.get(a)));
        int first = ids.get(idx[0]), last = ids.get(idx[idx.length - 1]);
        int added = 0;
        for (int i : idx) {
            if (mPendingSegmentSet.add(paths.get(i))) {
                mPendingSegments.add(paths.get(i));
                added++;
            }
        }
        if (added > 0) mQueuedRecordings.add(shortName);
        Log.i(TAG, "ENQUEUE " + shortName + "  segs=" + first + ".." + last
                + "  (new=" + added + ", total pending=" + mPendingSegments.size() + ")");
    }

    private static ArrayList<int[]> groupContinuous(int[] sorted) {
        ArrayList<int[]> groups = new ArrayList<>();
        int start = 0;
        for (int i = 1; i < sorted.length; i++) {
            if (sorted[i] != sorted[i - 1] + 1) {
                groups.add(Arrays.copyOfRange(sorted, start, i));
                start = i;
            }
        }
        groups.add(Arrays.copyOfRange(sorted, start, sorted.length));
        return groups;
    }
}
