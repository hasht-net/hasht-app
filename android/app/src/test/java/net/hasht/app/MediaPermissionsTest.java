package net.hasht.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.webkit.PermissionRequest;
import java.util.Arrays;
import java.util.HashSet;
import org.junit.Test;

public class MediaPermissionsTest {
    @Test public void requiresActiveOriginAtRequestAndInMainFrame() {
        String active = "https://chat.example";
        String other = "https://idp.example";
        assertTrue(HashtWebChromeClient.trusted(active, active, active, active));
        assertFalse(HashtWebChromeClient.trusted(null, active, active, active));
        assertFalse(HashtWebChromeClient.trusted(active, active, active, other));
        assertFalse(HashtWebChromeClient.trusted(active, active, other, active));
        assertFalse(HashtWebChromeClient.trusted(active, other, active, active));
    }

    @Test public void mapsOnlyCameraAndMicrophone() {
        String cam = PermissionRequest.RESOURCE_VIDEO_CAPTURE;
        String mic = PermissionRequest.RESOURCE_AUDIO_CAPTURE;
        assertEquals(new HashSet<>(Arrays.asList(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)),
            HashtWebChromeClient.mediaPermissions(new String[] { cam, mic }));
        assertTrue(HashtWebChromeClient.mediaPermissions(new String[] { cam, "unknown" }).isEmpty());
        assertTrue(HashtWebChromeClient.mediaPermissions(new String[0]).isEmpty());
    }
}
