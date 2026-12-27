/*
 * The MIT License
 *
 * Copyright (c) 2015, CloudBees, Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package org.jenkinsci.plugins.docker.workflow;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.jenkinsci.plugins.docker.workflow.DockerTestUtil.assumeNotWindows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.common.IdCredentials;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import com.google.common.collect.ImmutableSet;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.FilePath;
import hudson.Launcher;
import hudson.LauncherDecorator;
import hudson.model.Computer;
import hudson.model.Item;
import hudson.model.Node;
import hudson.model.Result;
import hudson.model.User;
import java.io.File;
import java.io.Serial;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Set;
import java.util.logging.Level;
import jenkins.model.Jenkins;
import jenkins.security.QueueItemAuthenticatorConfiguration;
import net.sf.json.JSONObject;
import org.apache.commons.text.StringEscapeUtils;
import org.jenkinsci.plugins.docker.commons.credentials.DockerRegistryEndpoint;
import org.jenkinsci.plugins.docker.workflow.client.ContainerClient;
import org.jenkinsci.plugins.docker.workflow.declarative.GlobalConfig;
import org.jenkinsci.plugins.structs.describable.DescribableModel;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.SnippetizerTester;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.steps.BodyExecutionCallback;
import org.jenkinsci.plugins.workflow.steps.BodyInvoker;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepConfigTester;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.jenkinsci.plugins.workflow.support.pickles.FilePathPickle;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.MockQueueItemAuthenticator;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;
import org.kohsuke.stapler.DataBoundConstructor;
import test.ssh_agent.OutboundAgent;

class RegistryEndpointStepTest {

    @RegisterExtension
    private final JenkinsSessionExtension rr = new JenkinsSessionExtension();
    @AutoClose
    private final LogRecorder logging = new LogRecorder();
    @RegisterExtension
    private static final BuildWatcherExtension bw = new BuildWatcherExtension();

    @Issue("JENKINS-51395")
    @Test
    void configRoundTrip() throws Throwable {
        logging.record(DescribableModel.class, Level.FINE);
        rr.then(r -> {
        { // Recommended syntax.
            SnippetizerTester st = new SnippetizerTester(r);
            RegistryEndpointStep step = new RegistryEndpointStep(new DockerRegistryEndpoint("https://myreg/", null));
            step.setToolName("");
            st.assertRoundTrip(step, "withDockerRegistry(url: 'https://myreg/') {\n    // some block\n}");
            step = new RegistryEndpointStep(new DockerRegistryEndpoint(null, "hubcreds"));
            st.assertRoundTrip(step, "withDockerRegistry(credentialsId: 'hubcreds') {\n    // some block\n}");
            step = new RegistryEndpointStep(new DockerRegistryEndpoint("https://myreg/", "mycreds"));
            step.setToolName("ce");
            st.assertRoundTrip(step, "withDockerRegistry(credentialsId: 'mycreds', toolName: 'ce', url: 'https://myreg/') {\n    // some block\n}");
        }
        { // Older syntax.
            WorkflowJob p = r.createProject(WorkflowJob.class, "p");
            p.setDefinition(new CpsFlowDefinition("node {withDockerRegistry(registry: [url: 'https://docker.my.com/'], toolName: 'irrelevant') {}}", true));
            r.buildAndAssertSuccess(p);
            p.setDefinition(new CpsFlowDefinition("node {withDockerRegistry(registry: [url: 'https://docker.my.com/']) {}}", true));
            r.buildAndAssertSuccess(p);
            p.setDefinition(new CpsFlowDefinition("node {withDockerRegistry([url: 'https://docker.my.com/']) {}}", true));
            r.buildAndAssertSuccess(p);
            // and new, just in case SnippetizerTester is faking it:
            p.setDefinition(new CpsFlowDefinition("node {withDockerRegistry(url: 'https://docker.my.com/') {}}", true));
            r.buildAndAssertSuccess(p);
        }
        { // UI form.
            IdCredentials registryCredentials = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "registryCreds", null, "me", "pass");
            CredentialsProvider.lookupStores(r.jenkins).iterator().next().addCredentials(Domain.global(), registryCredentials);
            StepConfigTester sct = new StepConfigTester(r);
            RegistryEndpointStep step = new RegistryEndpointStep(new DockerRegistryEndpoint("https://docker.my.com/", "registryCreds"));
            step = sct.configRoundTrip(step);
            DockerRegistryEndpoint registry = step.getRegistry();
            assertNotNull(registry);
            assertEquals("https://docker.my.com/", registry.getUrl());
            assertEquals("registryCreds", registry.getCredentialsId());
            // TODO check toolName
        }
        });
    }

    @Test
    void stepExecutionWithCredentials() throws Throwable {
        assumeNotWindows();

        rr.then(r -> {
        IdCredentials registryCredentials = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "registryCreds", null, "me", "s3cr3t");
        CredentialsProvider.lookupStores(r.jenkins).iterator().next().addCredentials(Domain.global(), registryCredentials);

        WorkflowJob p = r.createProject(WorkflowJob.class, "prj");
        p.setDefinition(new CpsFlowDefinition(
            """
                node {
                  mockDockerLogin {
                    withDockerRegistry(url: 'https://my-reg:1234', credentialsId: 'registryCreds') {
                    }
                  }
                }""", true));
        WorkflowRun b = r.buildAndAssertSuccess(p);
        r.assertBuildStatusSuccess(r.waitForCompletion(b));
        r.assertLogContains("docker login -u me -p ******** https://my-reg:1234", b);
        r.assertLogNotContains("s3cr3t", b);
        });
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/issues/628")
    @Test
    void nestedKeepsOuterLogin() throws Throwable {
        assumeNotWindows();

        rr.then(r -> {
        IdCredentials registryCredentials = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "registryCreds", null, "me", "s3cr3t");
        CredentialsProvider.lookupStores(r.jenkins).iterator().next().addCredentials(Domain.global(), registryCredentials);

        WorkflowJob p = r.createProject(WorkflowJob.class, "prj");
        // mockDockerLogin never writes a config, so stand in for the outer login by hand.
        p.setDefinition(new CpsFlowDefinition(
            """
                node {
                  mockDockerLogin {
                    withDockerRegistry(url: 'https://repo1.my.com', credentialsId: 'registryCreds') {
                      writeFile file: "${env.DOCKER_CONFIG}/config.json", text: '{"auths":{"repo1.my.com":{"auth":"b3V0ZXI="}}}'
                      def outer = env.DOCKER_CONFIG
                      withDockerRegistry(url: 'https://repo2.my.com', credentialsId: 'registryCreds') {
                        if (env.DOCKER_CONFIG == outer) { error 'expected a separate config' }
                        echo "inner config: ${readFile(env.DOCKER_CONFIG + '/config.json')}"
                      }
                    }
                  }
                }""", true));
        WorkflowRun b = r.buildAndAssertSuccess(p);
        // the agent's own ~/.docker/config.json may add other settings, so only look for the carried-over entry
        r.assertLogContains("\"repo1.my.com\":{\"auth\":\"b3V0ZXI=\"}", b);
        });
    }

    @Test
    void copyAuthsKeepsExistingEntries() throws Exception {
        File dir = Files.createTempDirectory("auths").toFile();
        try {
            FilePath from = new FilePath(new File(dir, "from.json"));
            FilePath to = new FilePath(new File(dir, "to.json"));
            from.write("{\"auths\":{\"a.my.com\":{\"auth\":\"old\"},\"b.my.com\":{\"auth\":\"b\"}}}", "UTF-8");
            to.write("{\"proxies\":{},\"auths\":{\"a.my.com\":{\"auth\":\"new\"}}}", "UTF-8");
            RegistryEndpointStep.copyAuths(from, to);
            JSONObject auths = JSONObject.fromObject(to.readToString()).getJSONObject("auths");
            assertEquals("new", auths.getJSONObject("a.my.com").getString("auth"));
            assertEquals("b", auths.getJSONObject("b.my.com").getString("auth"));
            assertTrue(JSONObject.fromObject(to.readToString()).has("proxies"));
        } finally {
            new FilePath(dir).deleteRecursive();
        }
    }

    @Issue("JENKINS-75948")
    @Test
    void dockerFromBuildPath() throws Throwable {
        assumeNotWindows();

        rr.then(r -> {
        IdCredentials registryCredentials = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "registryCreds", null, "me", "s3cr3t");
        CredentialsProvider.lookupStores(r.jenkins).iterator().next().addCredentials(Domain.global(), registryCredentials);
        // Like tools { dockerTool 'x' }: docker is only on the PATH of the build. mockDockerLogin means it never runs.
        File toolBin = new File(r.jenkins.getRootDir(), "docker-tool/bin");
        assertTrue(toolBin.mkdirs());
        assertTrue(new File(toolBin, "docker").createNewFile());

        WorkflowJob p = r.createProject(WorkflowJob.class, "prj");
        p.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                        "  withEnv(['PATH+DOCKER=" + toolBin.getAbsolutePath() + "']) {\n" +
                        "    mockDockerLogin {\n" +
                        "      withDockerRegistry(url: 'https://my-reg:1234', credentialsId: 'registryCreds') {\n" +
                        "      }\n" +
                        "    }\n" +
                        "  }\n" +
                        "}", true));
        WorkflowRun b = r.buildAndAssertSuccess(p);
        // the launcher quotes the path when it has a space, so check the path and the arguments separately
        r.assertLogContains(toolBin.getAbsolutePath() + "/docker", b);
        r.assertLogContains("login -u me -p ******** https://my-reg:1234", b);
        });
    }

    @Test
    void usesConfiguredContainerClientForLogin() throws Throwable {
        assumeNotWindows();

        rr.then(r -> {
            IdCredentials registryCredentials = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "registryCreds", null, "me", "s3cr3t");
            CredentialsProvider.lookupStores(r.jenkins).iterator().next().addCredentials(Domain.global(), registryCredentials);
            GlobalConfig.get().setContainerClient(ContainerClient.PODMAN);
            GlobalConfig.get().save();
            // Place a mock podman in a directory containing spaces to verify both absolute-path lookup and quoting handling.
            File toolBin = new File(r.jenkins.getRootDir(), "podman tool/bin");
            assertTrue(toolBin.mkdirs());
            assertTrue(new File(toolBin, "podman").createNewFile());

            WorkflowJob p = r.createProject(WorkflowJob.class, "prj");
            p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                            "  withEnv(['PATH+PODMAN=" + toolBin.getAbsolutePath() + "']) {\n" +
                            "    mockDockerLogin {\n" +
                            "      withDockerRegistry(url: 'https://my-reg:1234', credentialsId: 'registryCreds') {\n" +
                            "      }\n" +
                            "    }\n" +
                            "  }\n" +
                            "}", true));
            WorkflowRun b = r.buildAndAssertSuccess(p);
            r.assertLogContains(toolBin.getAbsolutePath() + "/podman", b);
            // docker-commons strips the URL scheme when the executable ends with "podman" (RegistryKeyMaterialFactory#registry).
            r.assertLogContains("login -u me -p ******** my-reg:1234", b);
            r.assertLogNotContains("https://my-reg:1234", b);
            r.assertLogNotContains("docker login", b);
            r.assertLogNotContains("s3cr3t", b);
        });
    }

    @Test
    void blankToolNameStillFindsSelectedClientOnBuildPath() throws Throwable {
        assumeNotWindows();

        rr.then(r -> {
            IdCredentials registryCredentials = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "registryCreds", null, "me", "s3cr3t");
            CredentialsProvider.lookupStores(r.jenkins).iterator().next().addCredentials(Domain.global(), registryCredentials);
            GlobalConfig.get().setContainerClient(ContainerClient.PODMAN);
            GlobalConfig.get().save();
            File toolBin = new File(r.jenkins.getRootDir(), "podman blank tool/bin");
            assertTrue(toolBin.mkdirs());
            assertTrue(new File(toolBin, "podman").createNewFile());

            WorkflowJob p = r.createProject(WorkflowJob.class, "prj");
            p.setDefinition(new CpsFlowDefinition(
                    "node {\n" +
                            "  withEnv(['PATH+PODMAN=" + toolBin.getAbsolutePath() + "']) {\n" +
                            "    mockDockerLogin {\n" +
                            "      withDockerRegistry(url: 'https://my-reg:1234', credentialsId: 'registryCreds', toolName: '   ') {\n" +
                            "      }\n" +
                            "    }\n" +
                            "  }\n" +
                            "}", true));
            WorkflowRun b = r.buildAndAssertSuccess(p);
            r.assertLogContains(toolBin.getAbsolutePath() + "/podman", b);
            // docker-commons strips the URL scheme when the executable ends with "podman" (RegistryKeyMaterialFactory#registry).
            r.assertLogContains("login -u me -p ******** my-reg:1234", b);
            r.assertLogNotContains("https://my-reg:1234", b);
            r.assertLogNotContains("docker login", b);
            r.assertLogNotContains("s3cr3t", b);
        });
    }

    @Test
    void stepExecutionWithCredentialsAndQueueItemAuthenticator() throws Throwable {
        assumeNotWindows();

        rr.then(r -> {
        r.getInstance().setSecurityRealm(r.createDummySecurityRealm());
        MockAuthorizationStrategy auth = new MockAuthorizationStrategy()
                .grant(Jenkins.READ).everywhere().to("alice", "bob")
                .grant(Computer.BUILD).everywhere().to("alice", "bob")
                // Item.CONFIGURE implies Credentials.USE_ITEM, which is what CredentialsProvider.findCredentialById
                // uses when determining whether to include item-scope credentials in the search.
                .grant(Item.CONFIGURE).everywhere().to("alice");
        r.getInstance().setAuthorizationStrategy(auth);

        IdCredentials registryCredentials = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "registryCreds", null, "me", "s3cr3t");
        CredentialsProvider.lookupStores(r.jenkins).iterator().next().addCredentials(Domain.global(), registryCredentials);

            String script = """
                node {
                  mockDockerLogin {
                    withDockerRegistry(url: 'https://my-reg:1234', credentialsId: 'registryCreds') {
                    }
                  }
                }""";
        WorkflowJob p1 = r.createProject(WorkflowJob.class, "prj1");
        p1.setDefinition(new CpsFlowDefinition(script, true));
        WorkflowJob p2 = r.createProject(WorkflowJob.class, "prj2");
        p2.setDefinition(new CpsFlowDefinition(script, true));

        QueueItemAuthenticatorConfiguration.get()
                .getAuthenticators()
                .replace(new MockQueueItemAuthenticator()
                        .authenticate(
                                p1.getFullName(), User.getById("alice", true).impersonate2())
                        .authenticate(
                                p2.getFullName(), User.getById("bob", true).impersonate2()));

        // Alice has Credentials.USE_ITEM permission and should be able to use the credential.
        WorkflowRun b1 = r.buildAndAssertSuccess(p1);
        r.assertLogContains("docker login -u me -p ******** https://my-reg:1234", b1);
        r.assertLogNotContains("s3cr3t", b1);

        // Bob does not have Credentials.USE_ITEM permission and should not be able to use the credential.
        r.assertBuildStatus(Result.FAILURE, p2.scheduleBuild2(0));
        });
    }

    @Issue("JENKINS-75679")
    @Test
    void noFilePathPickle() throws Throwable {
        try (var agent = new OutboundAgent()) {
            var connectionDetails = agent.start();
            rr.then(r -> {
                OutboundAgent.createAgent(r, "remote", connectionDetails);
                var registryCredentials = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "registryCreds", null, "me", "s3cr3t");
                CredentialsProvider.lookupStores(r.jenkins).iterator().next().addCredentials(Domain.global(), registryCredentials);
                var p = r.createProject(WorkflowJob.class, "p");
                p.setDefinition(new CpsFlowDefinition(
                    """
                    node('remote') {
                      mockDockerLogin {
                        withDockerRegistry(url: 'https://my-reg:1234', credentialsId: 'registryCreds') {
                          semaphore 'wait'
                        }
                      }
                    }
                    """, true));
                var b = p.scheduleBuild2(0).waitForStart();
                SemaphoreStep.waitForStart("wait/1", b);
            });
            @SuppressWarnings("deprecation")
            var verboten = FilePathPickle.class.getName();
            assertThat(StringEscapeUtils.escapeJava(Files.readString(rr.getHome().toPath().resolve("jobs/p/builds/1/program.dat"), StandardCharsets.ISO_8859_1)), not(containsString(verboten)));
            rr.then(r -> {
                var b = r.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
                SemaphoreStep.success("wait/1", null);
                r.assertBuildStatusSuccess(r.waitForCompletion(b));
                r.assertLogContains("docker login -u me -p ******** https://my-reg:1234", b);
                r.assertLogNotContains("s3cr3t", b);
            });
        }
    }

    public static class MockLauncherStep extends Step {
        
        @DataBoundConstructor
        public MockLauncherStep() {}

        @Override
        public StepExecution start(StepContext stepContext) {
            return new Execution(this, stepContext);
        }

        public static class Execution extends StepExecution {

            @Serial
            private static final long serialVersionUID = 1;

            private final transient MockLauncherStep step;

            Execution(MockLauncherStep step, StepContext context) {
                super(context);
                this.step = step;
            }
            
            @Override public boolean start() throws Exception {
                getContext().newBodyInvoker().
                        withContext(BodyInvoker.mergeLauncherDecorators(getContext().get(LauncherDecorator.class), new Decorator())).
                        withCallback(BodyExecutionCallback.wrap(getContext())).
                        start();
                return false;
            }

            @Override
            public void stop(@NonNull Throwable throwable) {
                
            }
        }
        private static class Decorator extends LauncherDecorator implements Serializable {

            @Serial
            private static final long serialVersionUID = 1;
            @NonNull
            @Override public Launcher decorate(@NonNull Launcher launcher, @NonNull Node node) {
                return launcher.decorateByPrefix("true");
            }
        }
        @TestExtension public static class DescriptorImpl extends StepDescriptor {

            @Override
            public Set<? extends Class<?>> getRequiredContext() {
                return ImmutableSet.of(Launcher.class);
            }

            @Override public String getFunctionName() {
                return "mockDockerLogin";
            }
            @NonNull
            @Override public String getDisplayName() {
                return "Mock Docker Login";
            }
            @Override public boolean takesImplicitBlockArgument() {
                return true;
            }
        }
    }
}
