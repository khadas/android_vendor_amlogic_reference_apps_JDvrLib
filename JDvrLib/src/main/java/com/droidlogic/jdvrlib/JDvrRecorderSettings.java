package com.droidlogic.jdvrlib;

import android.media.tv.tuner.dvr.DvrSettings;

public class JDvrRecorderSettings {
    public int recorderBufferSize;
    public int filterBufferSize;
    public int segmentSize;
    public int segmentDuration;            // in sec
    // DRM related
    public boolean dvrEncrypting;          // It is true in case:
                                           // 1) the input stream is encrypted/scrambled, or
                                           // 2) JDvrRecorder itself needs to encrypt the input stream (self encrypting)
    public int dvrEncMode;                 // 1: "r2r" mode, 2: "tse" mode, 3: "self encrypting" mode
    public int dvrBlockSize;               // for "r2r" mode only
    public JDvrRecorderSettings() {
        recorderBufferSize = 188 * 32768 * 3;
        filterBufferSize = 188 * 4096;
        segmentSize = 100 * 1024 * 1024;
        segmentDuration = 60;
        dvrEncrypting = false;
        dvrEncMode = 0;
        dvrBlockSize = 0;
    }
    public DvrSettings getDvrSettings() {
        return DvrSettings
                .builder()
                .setStatusMask(0)
                .setDataFormat(DvrSettings.DATA_FORMAT_TS)
                .setLowThreshold(250L)
                .setHighThreshold(750L)
                .setPacketSize(188L)
                .build();
    }
}
