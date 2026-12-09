package com.tem.minerador;

import android.app.Activity;

import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/** Controls immersive mode only while the user has enabled video fullscreen. */
@CapacitorPlugin(name = "Fullscreen")
public class FullscreenPlugin extends Plugin {

    @PluginMethod
    public void set(PluginCall call) {
        final boolean enabled = call.getBoolean("enabled", false);
        final Activity activity = getActivity();
        if (activity == null) {
            call.reject("sem atividade");
            return;
        }
        activity.runOnUiThread(() -> {
            if (activity instanceof MainActivity) {
                ((MainActivity) activity).setImmersiveFullscreen(enabled);
                call.resolve();
            } else {
                call.reject("atividade incompatível");
            }
        });
    }
}
