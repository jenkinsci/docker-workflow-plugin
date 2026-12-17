package org.jenkinsci.plugins.docker.workflow;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;

import hudson.FilePath;
import hudson.Util;
import hudson.remoting.VirtualChannel;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import org.jenkinsci.plugins.durabletask.FileMonitoringTask;
import org.junit.Test;

public class WindowsKillScriptTest {

    @Test public void scriptIsPackagedAsAscii() throws Exception {
        String script = WithContainerStep.windowsKillScript();
        assertThat(script, containsString("[Parameter(Mandatory = $true)] [string] $Cookie"));
        byte[] bytes = script.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < bytes.length; i++) {
            // Windows PowerShell 5.1 reads scripts without a byte order mark in the ANSI code page
            assertThat("non-ASCII character at offset " + i, (bytes[i] & 0x80) == 0, is(true));
        }
    }

    /** Functions in the script only use their parameters and local variables, see the comment at its top. */
    @Test public void scriptDoesNotShareStateBetweenFunctions() throws Exception {
        String script = WithContainerStep.windowsKillScript();
        assertThat(script, containsString("Set-StrictMode -Version 3.0"));
        for (String scope : List.of("$script:", "$global:", "${script:", "${global:")) {
            assertThat(scope, script.toLowerCase(Locale.ROOT).contains(scope), is(false));
        }
    }

    @Test public void killCommand() {
        assertThat(WithContainerStep.windowsKillCommand("docker", "abc123", "pwsh", "C:/j/ws@tmp/docker-workflow/kill-windows.ps1", "durable-0123", "@"), is(List.of(
            "docker", "exec", "abc123",
            "pwsh", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", "C:/j/ws@tmp/docker-workflow/kill-windows.ps1",
            "-Cookie", "durable-0123", "-Separator", "@")));
    }

    /** On Windows the workspace path ends with a slash, which must not put the script inside the workspace. */
    @Test public void scriptDirectoryIsWorkspaceTmpSibling() {
        for (String ws : List.of("C:/Jenkins/workspace/job/", "C:/Jenkins/workspace/job")) {
            FilePath dir = WithContainerStep.windowsKillDirectory(new FilePath((VirtualChannel) null, ws));
            // FilePath joins with backslashes when run on Windows
            assertThat(ws, dir.getRemote().replace('\\', '/'), is("C:/Jenkins/workspace/job@tmp/docker-workflow"));
        }
    }

    /**
     * {@code kill-windows.ps1} finds the processes of a step by recomputing durable-task's cookie from the
     * working directory on their command line. Fail here if durable-task changes how the cookie is computed.
     */
    @Test public void cookieIsDigestOfWorkingDirectory() throws Exception {
        Method cookieFor = FileMonitoringTask.class.getDeclaredMethod("cookieFor", FilePath.class);
        cookieFor.setAccessible(true);
        for (String path : List.of("C:\\Jenkins\\workspace\\my job", "C:\\Jenkins\\workspace\\pipeline@2\\sub dir")) {
            FilePath ws = new FilePath(new File(path));
            String sha256 = Util.toHexString(MessageDigest.getInstance("SHA-256").digest(ws.getRemote().getBytes(StandardCharsets.UTF_8)));
            String md5 = Util.getDigestOf(ws.getRemote());
            String cookie = (String) cookieFor.invoke(null, ws);
            assertThat(cookie + " for " + ws.getRemote(), cookie.equals("durable-" + sha256) || cookie.equals("durable-" + md5), is(true));
        }
    }
}
