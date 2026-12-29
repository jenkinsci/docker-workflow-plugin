package org.jenkinsci.plugins.docker.workflow;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

import hudson.EnvVars;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;

class WithContainerStepEnvTest {

    @Issue("JENKINS-56883")
    @Test
    void proxyVariablesMatchingHostAreKept() {
        EnvVars host = new EnvVars("https_proxy", "http://proxy:8080", "NO_PROXY", "localhost", "FOO", "bar", "PATH", "/usr/bin");
        EnvVars env = new EnvVars(host);
        env.put("BAR", "baz");
        EnvVars reduced = WithContainerStep.reducedEnvironment(env, host);
        assertThat(reduced.get("https_proxy"), is("http://proxy:8080"));
        assertThat(reduced.get("NO_PROXY"), is("localhost"));
        assertThat(reduced.get("BAR"), is("baz"));
        assertThat(reduced.get("FOO"), nullValue());
        assertThat(reduced.get("PATH"), nullValue());
    }

    @Issue("JENKINS-56883")
    @Test
    void proxyVariablesAreMatchedCaseInsensitively() {
        EnvVars host = new EnvVars("https_proxy", "http://proxy:8080");
        EnvVars env = new EnvVars("HTTPS_PROXY", "http://proxy:8080");
        EnvVars reduced = WithContainerStep.reducedEnvironment(env, host);
        assertThat(reduced.get("HTTPS_PROXY"), is("http://proxy:8080"));
    }
}
