package com.droidlogic.jdvrlib;

import android.util.Log;
import dalvik.system.PathClassLoader;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Objects;

public class JDvrCipher
{
    private static final String TAG = JDvrCipher.class.getSimpleName();
    final private Cipher mCipher;

    // Public Methods
    public JDvrCipher(int mode) throws Exception {
        final String cpuID = getCpuID();
        if (cpuID == null) {
            throw new RuntimeException("Fails to get CPU ID");
        }
        Log.d(TAG,"cpu id:"+cpuID+", len:"+cpuID.length());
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
        String content = readCpuChipId();
        return (content != null) ? content.substring(10,42) : null;
    }

    public static String readCpuChipId() {
        try {
            String jarPath = "/vendor/framework/droidlogic.software.core.jar";
            ClassLoader loader = new PathClassLoader(jarPath, ClassLoader.getSystemClassLoader());
            Class<?> clazz = Class.forName("com.droidlogic.app.SystemControlManager", true, loader);
            Method getInstanceMethod = clazz.getMethod("getInstance");
            Object instance = getInstanceMethod.invoke(null);
            Method readSysFsMethod = clazz.getMethod("readSysFs", String.class);
            Object result = readSysFsMethod.invoke(instance, "/proc/cpu_chipid");
            return result != null ? result.toString() : null;
        } catch (Exception e) {
            Log.e(TAG, "Reflection error", e);
            return null;
        }
    }
}
