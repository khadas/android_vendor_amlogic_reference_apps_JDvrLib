package com.droidlogic.jdvrlib;

import android.util.Log;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

public class JDvrCipher
{
    private final String TAG = JDvrCipher.class.getSimpleName();
    final private Cipher mCipher;

    // Public Methods
    public JDvrCipher(int mode) throws Exception {
        final String cpuID = getCpuID();
        final byte[] key = JDvrCommon.hexStringToByteArray(cpuID);
        SecretKeySpec secretKey = new SecretKeySpec(key, "RC4");
        Log.d(TAG,"secret key is "+JDvrCommon.bytesToHex(secretKey.getEncoded()));
        mCipher = Cipher.getInstance("RC4");
        mCipher.init(mode, secretKey);
    }
    final public Cipher cipher() {
        return mCipher;
    }
    // Private Methods
    private static String getCpuID() throws IOException {
        BufferedReader reader = new BufferedReader(new FileReader("/proc/cpu_chipid"));
        return reader.readLine().substring(10);
    }
}
