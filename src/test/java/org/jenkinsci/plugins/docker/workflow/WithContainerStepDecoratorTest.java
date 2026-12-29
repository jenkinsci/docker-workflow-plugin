package org.jenkinsci.plugins.docker.workflow;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Proc;
import hudson.remoting.VirtualChannel;
import hudson.util.StreamTaskListener;
import hudson.util.VersionNumber;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * The {@code docker exec} command line {@link WithContainerStep}'s launcher builds, without a container engine.
 */
@WithJenkins
class WithContainerStepDecoratorTest {

    private JenkinsRule r;

    private static final String WS = "/ws";
    private static final String DIR = "/only-in-container";

    /** What {@code inside} passes as the exec user, set only with {@code EXEC_AS_AGENT_USER}. */
    private String execUser;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        r = rule;
    }

    @Test
    void podmanUsesWorkdir() throws Exception {
        Launched l = launch(new VersionNumber("4.9.3"), true, DIR);
        assertEquals(List.of("docker", "exec", "--workdir", DIR, "c1", "pwd"), withoutEnv(l.cmds));
        assertEquals(WS, l.pwd);
    }

    @Test
    void podmanUsesEnv() throws Exception {
        assertThat(launch(new VersionNumber("4.9.3"), true, DIR).cmds, hasItem("--env"));
    }

    @Test
    void podmanBefore1UsesCd() throws Exception {
        Launched l = launch(new VersionNumber("0.12.1"), true, DIR);
        assertThat(l.cmds, not(hasItem("--workdir")));
        assertEquals(List.of("sh", "-c", "cd '" + DIR + "'; exec \"$@\"", "--", "pwd"), l.cmds.subList(l.cmds.indexOf("c1") + 1, l.cmds.size()));
        assertEquals(WS, l.pwd);
    }

    @Test
    void dockerUsesWorkdirFrom17_12() throws Exception {
        Launched l = launch(new VersionNumber("17.12.0"), false, DIR);
        assertEquals(List.of("docker", "exec", "--workdir", DIR, "c1", "pwd"), withoutEnv(l.cmds));
        assertEquals(WS, l.pwd);
    }

    @Test
    void dockerBefore17_12UsesCd() throws Exception {
        Launched l = launch(new VersionNumber("17.11.0"), false, DIR);
        assertThat(l.cmds, not(hasItem("--workdir")));
        assertThat(l.cmds.subList(l.cmds.indexOf("c1") + 1, l.cmds.size()), contains("sh", "-c", "cd '" + DIR + "'; exec \"$@\"", "--", "pwd"));
        assertEquals(WS, l.pwd);
    }

    @Test
    void execUserIsPassedToDockerExec() throws Exception {
        execUser = "1000:1000";
        Launched l = launch(new VersionNumber("17.12.0"), false, DIR);
        assertEquals(List.of("docker", "exec", "--user", "1000:1000", "--workdir", DIR, "c1", "pwd"), withoutEnv(l.cmds));
        assertEquals(l.cmds.size(), l.masks == null ? l.cmds.size() : l.masks.length);
    }

    @Test
    void noExecUserByDefault() throws Exception {
        Launched l = launch(new VersionNumber("17.12.0"), false, WS);
        assertThat(l.cmds, not(hasItem("--user")));
    }

    @Test
    void workspaceItselfNeedsNothing() throws Exception {
        Launched l = launch(new VersionNumber("4.9.3"), true, WS);
        assertEquals(List.of("docker", "exec", "c1", "pwd"), withoutEnv(l.cmds));
        assertEquals(WS, l.pwd);
    }

    @Test
    void emptyEnvNameIsDropped() throws Exception {
        Launched l = launch(new VersionNumber("17.12.0"), false, WS, new EnvVars(), "=build", "=");
        assertThat(l.cmds, hasItem("FOO=bar"));
        assertThat(l.cmds, not(hasItem("=build")));
        assertThat(l.cmds, not(hasItem("=")));
    }

    @Issue("JENKINS-56883")
    @Test
    void proxyVariablesMatchingHostArePassed() throws Exception {
        EnvVars host = new EnvVars("https_proxy", "http://proxy:8080", "NO_PROXY", "localhost", "FOO", "bar");
        Launched l = launch(new VersionNumber("17.12.0"), false, WS, new EnvVars(), host,
                "https_proxy=http://proxy:8080", "NO_PROXY=localhost", "BAR=baz");
        assertThat(l.cmds, hasItem("https_proxy=http://proxy:8080"));
        assertThat(l.cmds, hasItem("NO_PROXY=localhost"));
        assertThat(l.cmds, hasItem("BAR=baz"));
        assertThat(l.cmds, not(hasItem("FOO=bar")));
    }

    @Issue("JENKINS-75610")
    @Test
    void dockerHostAddedForStepsWithoutIt() throws Exception {
        EnvVars dockerEnv = new EnvVars("DOCKER_HOST", "tcp://remote:2376");
        Launched l = launch(new VersionNumber("17.12.0"), false, WS, dockerEnv);
        assertThat(l.envs, hasItem("DOCKER_HOST=tcp://remote:2376"));
        assertThat(l.envs, hasItem("FOO=bar"));
        // only for docker exec itself, not passed on into the container
        assertThat(l.cmds, not(hasItem("DOCKER_HOST=tcp://remote:2376")));
    }

    @Test
    void stepDockerHostWins() throws Exception {
        EnvVars dockerEnv = new EnvVars("DOCKER_HOST", "tcp://remote:2376");
        Launched l = launch(new VersionNumber("17.12.0"), false, WS, dockerEnv, "DOCKER_HOST=tcp://other:2376");
        assertThat(l.envs, hasItem("DOCKER_HOST=tcp://other:2376"));
        assertThat(l.envs, not(hasItem("DOCKER_HOST=tcp://remote:2376")));
    }

    @Test
    void windowsBefore17_12UsesCd() throws Exception {
        Launched l = launchWindows("C:\\ws\\sub", "cmd", "/c", "\"\"C:\\ws@tmp\\script.bat\"\"");
        assertThat(l.cmds, not(hasItem("--workdir")));
        assertEquals(List.of("cmd", "/c", "cd", "/d", "\"C:\\ws\\sub\"", "&&", "call", "\"C:\\ws@tmp\\script.bat\""), afterContainer(l.cmds));
        assertEquals(WINDOWS_WS, l.pwd);
        assertEquals(l.cmds.size(), l.masks.length);
    }

    @Test
    void windowsBefore17_12InWorkspaceNeedsNoCd() throws Exception {
        Launched l = launchWindows(WINDOWS_WS, "cmd", "/c", "\"\"C:\\ws@tmp\\script.bat\"\"");
        assertEquals(List.of("cmd", "/c", "call", "\"C:\\ws@tmp\\script.bat\""), afterContainer(l.cmds));
        assertEquals(l.cmds.size(), l.masks.length);
    }

    @Test
    void windowsBefore17_12WrapsOtherCommands() throws Exception {
        Launched l = launchWindows("C:\\ws\\sub", "whoami");
        assertEquals(List.of("cmd", "/c", "cd", "/d", "\"C:\\ws\\sub\"", "&&", "whoami"), afterContainer(l.cmds));
        assertEquals(l.cmds.size(), l.masks.length);
    }

    private static final String WINDOWS_WS = "C:\\ws";

    private static List<String> afterContainer(List<String> cmds) {
        return cmds.subList(cmds.indexOf("c1") + 1, cmds.size());
    }

    private static final class Launched {
        List<String> cmds;
        List<String> envs;
        String pwd;
        boolean[] masks;
    }

    private Launched launch(VersionNumber version, boolean podman, String dir) throws Exception {
        return launch(version, podman, dir, new EnvVars());
    }

    private Launched launch(VersionNumber version, boolean podman, String dir, EnvVars dockerEnv, String... extraEnvs) throws Exception {
        return launch(version, podman, true, WS, dir, List.of("pwd"), dockerEnv, new EnvVars(), extraEnvs);
    }

    private Launched launch(VersionNumber version, boolean podman, String dir, EnvVars dockerEnv, EnvVars hostEnv, String... extraEnvs) throws Exception {
        return launch(version, podman, true, WS, dir, List.of("pwd"), dockerEnv, hostEnv, extraEnvs);
    }

    private Launched launchWindows(String dir, String... cmds) throws Exception {
        return launch(new VersionNumber("17.11.0"), false, false, WINDOWS_WS, dir, List.of(cmds), new EnvVars(), new EnvVars());
    }

    private Launched launch(VersionNumber version, boolean podman, boolean unix, String ws, String dir, List<String> cmds, EnvVars dockerEnv, EnvVars hostEnv, String... extraEnvs) throws Exception {
        Launched launched = new Launched();
        Launcher recorder = new Launcher.DummyLauncher(StreamTaskListener.fromStdout()) {
            @Override public Proc launch(ProcStarter starter) {
                launched.cmds = new ArrayList<>(starter.cmds());
                launched.envs = Arrays.asList(starter.envs());
                launched.pwd = starter.pwd() == null ? null : starter.pwd().getRemote();
                launched.masks = starter.masks();
                return new Proc() { // DummyLauncher's own launch throws
                    @Override public boolean isAlive() { return false; }
                    @Override public void kill() {}
                    @Override public int join() { return 0; }
                    @Override public InputStream getStdout() { return null; }
                    @Override public InputStream getStderr() { return null; }
                    @Override public OutputStream getStdin() { return null; }
                };
            }
            @Override public boolean isUnix() {
                return unix;
            }
        };
        WithContainerStep.Decorator decorator = new WithContainerStep.Decorator("c1", hostEnv, ws, null, version, podman, dockerEnv, execUser);
        List<String> envs = new ArrayList<>(List.of("FOO=bar"));
        envs.addAll(Arrays.asList(extraEnvs));
        // A Unix agent's path as is: new File(dir) would turn it into \... on Windows.
        decorator.decorate(recorder, r.jenkins).launch().cmds(cmds).pwd(new FilePath((VirtualChannel) null, dir)).envs(envs.toArray(new String[0])).join();
        return launched;
    }

    // --env pairs depend on the agent's environment; the rest of the command line does not
    private static List<String> withoutEnv(List<String> cmds) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < cmds.size(); i++) {
            if (cmds.get(i).equals("--env")) {
                i++;
            } else {
                out.add(cmds.get(i));
            }
        }
        return out;
    }
}
