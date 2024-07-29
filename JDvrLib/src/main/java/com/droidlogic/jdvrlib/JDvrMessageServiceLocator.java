package com.droidlogic.jdvrlib;

import android.util.Pair;
import android.util.Log;
import java.util.ArrayList;
import java.util.Objects;

public class JDvrMessageServiceLocator {
    private static ArrayList<Pair<String, JDvrMessage>> services = new ArrayList<>();
    final private static String TAG = JDvrMessageServiceLocator.class.getSimpleName();

    public static boolean registerService(String key, JDvrMessage service) {
        final String[] parts = key.split("[,#]");
        Log.d(TAG,"registerService key:\""+key+"\", service:"+service);
        if (parts.length<3) {
            Log.e(TAG,"registerService: given key \""+key+"\" is invalid");
            return false;
        }
        if (services.stream().anyMatch(p -> Objects.equals(p.first, key))) {
            Log.e(TAG,"Given key \""+key+"\" already exists");
            return false;
        }
        return services.add(new Pair<>(key,service));
    }
    public static boolean unregisterService(String key) {
        Log.d(TAG,"unregisterService key:\""+key+"\"");
        return services.removeIf(p -> Objects.equals(p.first, key));
    }
    public static JDvrMessage getService(String key) {
        final Pair<String, JDvrMessage> pair = services.stream().filter(p -> Objects.equals(p.first, key)).findFirst().orElse(null);
        return (pair != null) ? pair.second : null;
    }
    public static JDvrMessage getCounterpart(String key) {
        Log.d(TAG,"getCounterpart key:\""+key+"\"");
        final String[] parts = key.split("[,#]");
        if (parts.length<3) {
            Log.e(TAG,"getCounterpart: given key \""+key+"\" is invalid");
            return null;
        }
        final String target_class;
        if (parts[0].equals(JDvrRecorder.class.getSimpleName())) {
            target_class = JDvrPlayer.class.getSimpleName();
        } else if (parts[0].equals(JDvrPlayer.class.getSimpleName())) {
            target_class = JDvrRecorder.class.getSimpleName();
        } else {
            Log.e(TAG,"getCounterpart: given class \""+parts[0]+"\" is invalid");
            return null;
        }
        Pair<String, JDvrMessage> pair = services.stream().filter(p -> {
            final String[] parts2 = p.first.split("[,#]");
            if (parts2.length<3) {
                return false;
            }
            final boolean cond1 = (Objects.equals(parts2[0], target_class));
            final boolean cond2 = (Objects.equals(parts2[2], parts[2]));
            return cond1 && cond2;
        }).findFirst().orElse(null);
        Log.d(TAG,"getCounterpart returns:"+((pair != null) ? pair.first : null));
        return (pair != null) ? pair.second : null;
    }
}
