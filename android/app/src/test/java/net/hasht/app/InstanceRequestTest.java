package net.hasht.app;

import static org.junit.Assert.*;
import java.io.IOException;
import java.net.HttpURLConnection;
import org.junit.Test;

public class InstanceRequestTest {
    @Test public void validSelfHostedOriginDoesNotFollowRedirects() throws Exception {
        HttpURLConnection connection = InstanceRequest.open("http://localhost:3000/api/health", false);
        try {
            assertFalse(connection.getInstanceFollowRedirects());
        } finally {
            connection.disconnect();
        }
    }

    @Test public void relayRequiresHttpsAndNoUrlCredentials() throws Exception {
        for (String raw : new String[] {
            "http://relay.example/v1/register", "https://user:password@relay.example/v1/register",
            "file:///etc/passwd", "https://relay.example/v1/register#fragment",
            "https://relay.example\\@evil.example/v1/register"
        }) {
            try {
                InstanceRequest.open(raw, true);
                fail("Accepted " + raw);
            } catch (IOException expected) { }
        }
        HttpURLConnection connection = InstanceRequest.open("https://relay.example/v1/register", true);
        try {
            assertFalse(connection.getInstanceFollowRedirects());
        } finally {
            connection.disconnect();
        }
    }
}
