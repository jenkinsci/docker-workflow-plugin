package org.jenkinsci.plugins.docker.workflow.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.base.Optional;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Node;
import hudson.util.StreamTaskListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ContainerizedCGroupV2Test {

    private FilePath mountInfo;
    private DockerClient dockerClient;

    @BeforeEach
    void setUp() {
        mountInfo = mock(FilePath.class);
        Node node = mock(Node.class);
        when(node.createPath("/proc/1/mountinfo")).thenReturn(mountInfo);
        dockerClient = new DockerClient(new Launcher.LocalLauncher(StreamTaskListener.fromStderr()), node, null);
    }

    @Test
    void containerizedDocker() throws Exception {
        assertContainerized("mountinfo_containerized_docker");
    }

    @Test
    void containerizedPodman() throws Exception {
        assertContainerized("mountinfo_containerized_podman");
    }

    private void assertContainerized(String mountInfoFile) throws Exception {
        when(mountInfo.exists()).thenReturn(true);
        when(mountInfo.read()).thenReturn(getClass().getResourceAsStream(mountInfoFile));
        assertEquals(Optional.of("32199af8e73b51d2b9f7cc0cf2c2bb4ef1792c54a656f1c4da53858698396fd6"), dockerClient.getContainerIdIfContainerized());
    }

    @Test
    void notContainerized() throws Exception {
        when(mountInfo.exists()).thenReturn(true);
        when(mountInfo.read()).thenReturn(getClass().getResourceAsStream("mountinfo_not_containerized"));
        assertEquals(Optional.absent(), dockerClient.getContainerIdIfContainerized());
    }

    @Test
    void noMountInfo() throws Exception {
        when(mountInfo.exists()).thenReturn(false);
        assertEquals(Optional.absent(), dockerClient.getContainerIdIfContainerized());
    }
}
