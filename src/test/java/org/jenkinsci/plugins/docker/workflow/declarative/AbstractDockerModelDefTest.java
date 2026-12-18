package org.jenkinsci.plugins.docker.workflow.declarative;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.stringContainsInOrder;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.model.Result;
import hudson.model.Slave;
import hudson.slaves.EnvironmentVariablesNodeProperty;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jenkins.plugins.git.GitSampleRepoRule;
import jenkins.plugins.git.GitStep;
import jenkins.plugins.git.junit.jupiter.WithGitSampleRepo;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.BuildWatcherExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * JUnit 5 version of the parts of {@code AbstractModelDefTest} from pipeline-model-definition
 * that the Declarative tests here use, since that class is still JUnit 4.
 */
@WithJenkins
@WithGitSampleRepo
abstract class AbstractDockerModelDefTest {

    @RegisterExtension
    private static final BuildWatcherExtension BUILD_WATCHER = new BuildWatcherExtension();

    protected JenkinsRule j;
    protected GitSampleRepoRule sampleRepo;

    @BeforeEach
    void setUpJenkinsAndRepo(JenkinsRule j, GitSampleRepoRule sampleRepo) {
        this.j = j;
        this.sampleRepo = sampleRepo;
    }

    protected ExpectationsBuilder expect(String resource) {
        return new ExpectationsBuilder(Result.SUCCESS, resource);
    }

    protected ExpectationsBuilder expect(Result result, String resource) {
        return new ExpectationsBuilder(result, resource);
    }

    protected EnvBuilder env(Slave agent) {
        return new EnvBuilder(agent);
    }

    protected String pipelineSourceFromResources(String pipelineName) throws IOException {
        return fileContentsFromResources(pipelineName + ".groovy");
    }

    protected String fileContentsFromResources(String fileName) throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/" + fileName)) {
            assertNotNull(in, "No file contents for file " + fileName);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    protected void prepRepoWithJenkinsfile(String pipelineName) throws Exception {
        prepRepoWithJenkinsfileAndOtherFiles(pipelineName, Map.of());
    }

    protected void prepRepoWithJenkinsfileAndOtherFiles(String pipelineName, String... otherFiles) throws Exception {
        Map<String, String> otherMap = new HashMap<>();
        for (String otherFile : otherFiles) {
            otherMap.put(otherFile, otherFile);
        }
        prepRepoWithJenkinsfileAndOtherFiles(pipelineName, otherMap);
    }

    protected void prepRepoWithJenkinsfileAndOtherFiles(String pipelineName, Map<String, String> otherFiles) throws Exception {
        sampleRepo.init();
        sampleRepo.write("Jenkinsfile", pipelineSourceFromResources(pipelineName));
        sampleRepo.git("add", "Jenkinsfile");
        for (Map.Entry<String, String> otherFile : otherFiles.entrySet()) {
            sampleRepo.write(otherFile.getValue(), fileContentsFromResources(otherFile.getKey()));
            sampleRepo.git("add", otherFile.getValue());
        }
        sampleRepo.git("commit", "--message=files");
    }

    protected WorkflowRun getAndStartBuild(Folder folder, String projectName) throws Exception {
        WorkflowJob p = createWorkflowJob(folder, projectName);
        p.setDefinition(new CpsScmFlowDefinition(new GitStep(sampleRepo.toString()).createSCM(), "Jenkinsfile"));
        return p.scheduleBuild2(0).waitForStart();
    }

    protected WorkflowRun getAndStartNonRepoBuild(Folder folder, String pipelineScriptFile, String projectName) throws Exception {
        WorkflowJob p = createWorkflowJob(folder, projectName);
        p.setDefinition(new CpsFlowDefinition(pipelineSourceFromResources(pipelineScriptFile), true));
        return p.scheduleBuild2(0).waitForStart();
    }

    private WorkflowJob createWorkflowJob(Folder folder, String projectName) throws IOException {
        if (folder == null) {
            return j.createProject(WorkflowJob.class);
        }
        if (projectName == null) {
            projectName = "test" + (folder.getItems().size() + 1);
        }
        return folder.createProject(WorkflowJob.class, projectName);
    }

    protected class ExpectationsBuilder {
        private final Result result;
        private final String resource;
        private final Map<String, String> otherResources = new HashMap<>();
        private final List<String> logContains = new ArrayList<>();
        private final List<String> logNotContains = new ArrayList<>();
        private List<String> logContainsInOrder;
        private boolean runFromRepo = true;
        private Folder folder;
        private String projectName;

        private ExpectationsBuilder(Result result, String resource) {
            this.result = result;
            this.resource = resource;
        }

        public ExpectationsBuilder otherResource(String resource, String filename) {
            otherResources.put(resource, filename);
            return this;
        }

        public ExpectationsBuilder runFromRepo(boolean mode) {
            runFromRepo = mode;
            return this;
        }

        public ExpectationsBuilder inFolder(Folder folder) {
            this.folder = folder;
            return this;
        }

        public ExpectationsBuilder withProjectName(String projectName) {
            this.projectName = projectName;
            return this;
        }

        public ExpectationsBuilder logContains(String... logEntries) {
            logContains.addAll(Arrays.asList(logEntries));
            return this;
        }

        public ExpectationsBuilder logNotContains(String... logEntries) {
            logNotContains.addAll(Arrays.asList(logEntries));
            return this;
        }

        public ExpectationsBuilder logContainsInOrder(String... msgsInOrder) {
            logContainsInOrder = Arrays.asList(msgsInOrder);
            return this;
        }

        public WorkflowRun go() throws Exception {
            WorkflowRun run;
            if (runFromRepo) {
                prepRepoWithJenkinsfileAndOtherFiles(resource, otherResources);
                run = getAndStartBuild(folder, projectName);
            } else {
                run = getAndStartNonRepoBuild(folder, resource, projectName);
            }
            j.waitForCompletion(run);
            // Like AbstractModelDefTest: wait for the final message so the result is settled before asserting it.
            j.waitForMessage("Finished: " + result, run);
            j.assertBuildStatus(result, run);
            for (String entry : logContains) {
                j.assertLogContains(entry, run);
            }
            for (String entry : logNotContains) {
                j.assertLogNotContains(entry, run);
            }
            if (logContainsInOrder != null && !logContainsInOrder.isEmpty()) {
                assertThat(JenkinsRule.getLog(run), stringContainsInOrder(logContainsInOrder));
            }
            return run;
        }
    }

    protected static class EnvBuilder {
        private final Slave agent;
        private final Map<String, String> env = new HashMap<>();

        EnvBuilder(Slave agent) {
            this.agent = agent;
            env.put("ONAGENT", "true");
        }

        public EnvBuilder put(String key, String value) {
            env.put(key, value);
            return this;
        }

        public void set() throws IOException {
            List<EnvironmentVariablesNodeProperty.Entry> entries = new ArrayList<>(env.size());
            for (Map.Entry<String, String> entry : env.entrySet()) {
                entries.add(new EnvironmentVariablesNodeProperty.Entry(entry.getKey(), entry.getValue()));
            }
            agent.getNodeProperties().replace(new EnvironmentVariablesNodeProperty(entries));
        }
    }
}
