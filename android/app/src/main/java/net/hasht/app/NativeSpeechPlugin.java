package net.hasht.app;

import android.media.AudioAttributes;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads text aloud with the system TextToSpeech engine. Android's WebView has
 * no speechSynthesis, so the page's "Speak message" and /tts playback come
 * here instead. The page keeps its own queue: each speak() replaces whatever
 * is playing and resolves when it finishes or is stopped.
 */
@CapacitorPlugin(name = "NativeSpeech")
public class NativeSpeechPlugin extends Plugin {

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextToSpeech tts;
    /** Null until the engine reports in. */
    private Boolean ready;
    private final List<PluginCall> awaitingEngine = new ArrayList<>();
    /** A speak() that arrived while the engine was still starting. */
    private PluginCall waitingToSpeak;
    private final Map<String, PluginCall> speaking = new ConcurrentHashMap<>();

    /** Starts the engine on first use; most launches never speak. */
    private synchronized void startEngine() {
        if (tts != null) return;
        // Posted because a failing engine reports from inside the constructor,
        // before `tts` is assigned.
        tts = new TextToSpeech(getContext(), status -> main.post(() -> engineStarted(status)));
        tts.setAudioAttributes(new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build());
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            // Only the last chunk goes by the call's own id, so earlier ones
            // finishing or failing don't resolve it.
            @Override public void onStart(String id) {}
            @Override public void onDone(String id) { finish(id); }
            @Override public void onError(String id) { finish(id); }
            @Override public void onStop(String id, boolean interrupted) { finish(id.split("#", 2)[0]); }
        });
    }

    private synchronized void engineStarted(int status) {
        ready = status == TextToSpeech.SUCCESS;
        for (PluginCall call : awaitingEngine) resolveAvailable(call);
        awaitingEngine.clear();
        if (waitingToSpeak != null) say(waitingToSpeak);
        waitingToSpeak = null;
    }

    @PluginMethod
    public synchronized void available(PluginCall call) {
        startEngine();
        if (ready == null) awaitingEngine.add(call);
        else resolveAvailable(call);
    }

    @PluginMethod
    public synchronized void speak(PluginCall call) {
        if (call.getString("text", "").isEmpty()) {
            call.resolve();
            return;
        }
        startEngine();
        if (ready != null) {
            say(call);
            return;
        }
        if (waitingToSpeak != null) waitingToSpeak.resolve();
        waitingToSpeak = call;
    }

    private void say(PluginCall call) {
        if (!ready) {
            call.resolve();
            return;
        }
        Double rate = call.getDouble("rate", 1.0);
        tts.setSpeechRate(rate == null ? 1f : rate.floatValue());
        String id = UUID.randomUUID().toString();
        speaking.put(id, call);
        List<String> chunks = chunks(call.getString("text", ""), TextToSpeech.getMaxSpeechInputLength());
        for (int i = 0; i < chunks.size(); i++) {
            int queue = i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD;
            String chunkId = i == chunks.size() - 1 ? id : id + "#" + i;
            if (tts.speak(chunks.get(i), queue, null, chunkId) != TextToSpeech.SUCCESS) {
                tts.stop();
                finish(id);
                return;
            }
        }
    }

    /** The engine rejects over-long input outright, so split it, between words where possible. */
    static List<String> chunks(String text, int max) {
        List<String> out = new ArrayList<>();
        int start = 0;
        while (text.length() - start > max) {
            int end = start + max;
            int space = end;
            while (space > start && !Character.isWhitespace(text.charAt(space - 1))) space--;
            if (space > start) end = space;
            else if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
            out.add(text.substring(start, end));
            start = end;
        }
        out.add(text.substring(start));
        return out;
    }

    @PluginMethod
    public synchronized void stop(PluginCall call) {
        if (tts != null) tts.stop();
        finishAll();
        call.resolve();
    }

    @Override
    protected synchronized void handleOnDestroy() {
        if (tts != null) tts.shutdown();
        finishAll();
    }

    private void resolveAvailable(PluginCall call) {
        JSObject result = new JSObject();
        result.put("available", Boolean.TRUE.equals(ready));
        call.resolve(result);
    }

    private void finish(String id) {
        PluginCall call = speaking.remove(id);
        if (call != null) call.resolve();
    }

    private synchronized void finishAll() {
        if (waitingToSpeak != null) waitingToSpeak.resolve();
        waitingToSpeak = null;
        for (String id : new ArrayList<>(speaking.keySet())) finish(id);
    }
}
