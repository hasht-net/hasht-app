package net.hasht.app;

import android.Manifest;
import android.net.Uri;
import android.webkit.PermissionRequest;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeWebChromeClient;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

final class HashtWebChromeClient extends BridgeWebChromeClient {
    private final Bridge bridge;
    private final String activeOrigin;
    private final ActivityResultLauncher<String[]> launcher;
    private String pageOrigin;
    private PermissionRequest pending;
    private boolean inFlight;

    HashtWebChromeClient(Bridge bridge, String activeOrigin) {
        super(bridge);
        this.bridge = bridge;
        this.activeOrigin = activeOrigin;
        this.launcher = bridge.registerForActivityResult(
            new ActivityResultContracts.RequestMultiplePermissions(), this::onResult);
    }

    void pageStarted(String url) {
        pageOrigin = originOf(url);
        PermissionRequest request = pending;
        pending = null;
        if (request != null) request.deny();
    }

    void pageCommitted(String url) {
        pageOrigin = originOf(url);
    }

    @Override public void onPermissionRequest(PermissionRequest request) {
        Set<String> permissions = mediaPermissions(request.getResources());
        if (inFlight || permissions.isEmpty() || !trusted(request)) {
            request.deny();
            return;
        }
        if (hasPermissions(permissions)) {
            request.grant(request.getResources());
            return;
        }
        pending = request;
        inFlight = true;
        launcher.launch(permissions.toArray(new String[0]));
    }

    @Override public void onPermissionRequestCanceled(PermissionRequest request) {
        if (pending == request) pending = null;
    }

    private void onResult(Map<String, Boolean> result) {
        inFlight = false;
        PermissionRequest request = pending;
        pending = null;
        if (request == null) return;
        Set<String> permissions = mediaPermissions(request.getResources());
        if (trusted(request) && !permissions.isEmpty() &&
                permissions.stream().allMatch(permission -> Boolean.TRUE.equals(result.get(permission)))) {
            request.grant(request.getResources());
        } else {
            request.deny();
        }
    }

    private boolean hasPermissions(Set<String> permissions) {
        return permissions.stream().allMatch(permission -> ContextCompat.checkSelfPermission(bridge.getContext(), permission)
            == android.content.pm.PackageManager.PERMISSION_GRANTED);
    }

    private boolean trusted(PermissionRequest request) {
        return trusted(activeOrigin, pageOrigin, originOf(bridge.getWebView().getUrl()),
            request.getOrigin() == null ? null : originOf(request.getOrigin().toString()));
    }

    private static String originOf(String url) {
        return url == null ? null : ServerConfigPlugin.originKey(Uri.parse(url));
    }

    static boolean trusted(String active, String started, String current, String requester) {
        return active != null && active.equals(started) && active.equals(current) && active.equals(requester);
    }

    static Set<String> mediaPermissions(String[] resources) {
        Set<String> permissions = new LinkedHashSet<>();
        if (resources != null) for (String resource : resources) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) permissions.add(Manifest.permission.CAMERA);
            else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) permissions.add(Manifest.permission.RECORD_AUDIO);
            else {
                permissions.clear();
                break;
            }
        }
        return permissions;
    }
}
