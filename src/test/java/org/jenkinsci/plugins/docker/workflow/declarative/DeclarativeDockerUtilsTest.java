/*
 * The MIT License
 *
 * Copyright (c) 2017, CloudBees, Inc.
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

package org.jenkinsci.plugins.docker.workflow.declarative;

import static org.junit.jupiter.api.Assumptions.assumeFalse;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.collection.IsCollectionWithSize.hasSize;
import static org.hamcrest.core.IsInstanceOf.instanceOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.cloudbees.hudson.plugins.folder.Folder;
import com.cloudbees.hudson.plugins.folder.properties.FolderCredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.CredentialsStore;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import hudson.ExtensionList;
import hudson.Functions;
import hudson.model.Descriptor.FormException;
import hudson.model.Slave;
import org.jenkinsci.plugins.docker.commons.credentials.DockerRegistryEndpoint;
import org.jenkinsci.plugins.docker.workflow.DockerTestUtil;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link DeclarativeDockerUtils}.
 *
 * And related configurations like {@link DockerPropertiesProvider}.
 */
class DeclarativeDockerUtilsTest extends AbstractDockerModelDefTest {

    private static final UsernamePasswordCredentialsImpl globalCred;
    private static final UsernamePasswordCredentialsImpl folderCred;
    private static final UsernamePasswordCredentialsImpl grandParentCred;

    static {
        try {
            globalCred = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL,
                    "globalCreds", "sample", "bobby", "s3cr37");
            folderCred = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL,
                    "folderCreds", "other sample", "andrew", "s0mething");
            grandParentCred = new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL,
                    "grandParentCreds", "yet another sample", "leopold", "idunno");
        } catch (FormException e) {
            throw new RuntimeException(e);
        }
    }

    @BeforeEach
    void setup() throws Exception {
        CredentialsStore store = CredentialsProvider.lookupStores(j.jenkins).iterator().next();

        store.addCredentials(Domain.global(), globalCred);
    }

    @Test
    void plainSystemConfig() throws Exception {
        assumeFalse(Functions.isWindows(), "Fails using the version of Git installed on the Windows ACI agents on ci.jenkins.io");
        GlobalConfig.get().setDockerLabel("config_docker");
        GlobalConfig.get().setRegistry(new DockerRegistryEndpoint("https://docker.registry", globalCred.getId()));
        GlobalConfig.get().setAdditionalRunArgs("-v /tmp:/tmptest:ro,z");
        expect("org/jenkinsci/plugins/docker/workflow/declarative/declarativeDockerConfig")
                .logContains("Docker Label is: config_docker",
                        "Docker Run Additional Arguments are: -v /tmp:/tmptest:ro,z",
                        "Registry URL is: https://docker.registry",
                        "Registry Creds ID is: " + globalCred.getId()).go();
    }

    @Test
    void explicitRegistryDoesNotInheritConfiguredCredentials() {
        GlobalConfig.get().setRegistry(new DockerRegistryEndpoint("https://docker.registry", globalCred.getId()));

        DeclarativeDockerUtils.DockerRegistry other = DeclarativeDockerUtils.DockerRegistry.build("https://other.registry", null);
        assertEquals("https://other.registry", other.registry);
        assertNull(other.credential);

        DeclarativeDockerUtils.DockerRegistry same = DeclarativeDockerUtils.DockerRegistry.build("https://docker.registry", null);
        assertEquals(globalCred.getId(), same.credential);

        DeclarativeDockerUtils.DockerRegistry none = DeclarativeDockerUtils.DockerRegistry.build(null, null);
        assertEquals("https://docker.registry", none.registry);
        assertEquals(globalCred.getId(), none.credential);

        DeclarativeDockerUtils.DockerRegistry explicit = DeclarativeDockerUtils.DockerRegistry.build("https://other.registry", "folderCreds");
        assertEquals("folderCreds", explicit.credential);
    }

    @Test
    void testExtensionOrdinal() {
        ExtensionList<DockerPropertiesProvider> all = DockerPropertiesProvider.all();
        assertThat(all, hasSize(2));
        assertThat(all.get(0), instanceOf(FolderConfig.FolderDockerPropertiesProvider.class));
        assertThat(all.get(1), instanceOf(GlobalConfig.GlobalConfigDockerPropertiesProvider.class));
    }

    @Test
    void directParent() throws Exception {
        Folder folder = j.createProject(Folder.class);
        getFolderStore(folder).addCredentials(Domain.global(), folderCred);
        folder.addProperty(new FolderConfig("folder_docker", "", "https://folder.registry", folderCred.getId()));
        expect("org/jenkinsci/plugins/docker/workflow/declarative/declarativeDockerConfig")
                .inFolder(folder)
                .runFromRepo(false)
                .logContains("Docker Label is: folder_docker",
                        "Docker Run Additional Arguments are: ",
                        "Registry URL is: https://folder.registry",
                        "Registry Creds ID is: " + folderCred.getId()).go();
    }

    @Test
    void withDefaults() throws Exception {
        Folder folder = j.createProject(Folder.class);
        getFolderStore(folder).addCredentials(Domain.global(), folderCred);
        getFolderStore(folder).addCredentials(Domain.global(), grandParentCred);
        folder.addProperty(new FolderConfig("folder_docker", "", "https://folder.registry", folderCred.getId()));
        expect("org/jenkinsci/plugins/docker/workflow/declarative/declarativeDockerConfigWithOverride")
                .inFolder(folder)
                .runFromRepo(false)
                .logContains("Docker Label is: other-label",
                        "Docker Run Additional Arguments are: ",
                        "Registry URL is: https://other.registry",
                        "Registry Creds ID is: " + grandParentCred.getId()).go();
    }

    @Test
    void directParentNotSystem() throws Exception {
        GlobalConfig.get().setDockerLabel("config_docker");
        GlobalConfig.get().setAdditionalRunArgs("-v /tmp:/tmp1:ro,z");
        GlobalConfig.get().setRegistry(new DockerRegistryEndpoint("https://docker.registry", globalCred.getId()));
        Folder folder = j.createProject(Folder.class);
        getFolderStore(folder).addCredentials(Domain.global(), folderCred);
        folder.addProperty(new FolderConfig("folder_docker", "-v /tmp:/tmp2:ro,z", "https://folder.registry", folderCred.getId()));
        expect("org/jenkinsci/plugins/docker/workflow/declarative/declarativeDockerConfig")
                .inFolder(folder)
                .runFromRepo(false)
                .logContains("Docker Label is: folder_docker",
                        "Docker Run Additional Arguments are: -v /tmp:/tmp2:ro,z",
                        "Registry URL is: https://folder.registry",
                        "Registry Creds ID is: " + folderCred.getId())
                .logNotContains("Docker Label is: config_docker",
                        "Docker Run Additional Arguments are: -v /tmp:/tmp1:ro,z",
                        "Registry URL is: https://docker.registry",
                        "Registry Creds ID is: " + globalCred.getId()).go();
    }

    @Test
    void grandParent() throws Exception {
        Folder grandParent = j.createProject(Folder.class);
        getFolderStore(grandParent).addCredentials(Domain.global(), grandParentCred);
        grandParent.addProperty(new FolderConfig("parent_docker", "", "https://parent.registry", grandParentCred.getId()));
        Folder parent = grandParent.createProject(Folder.class, "testParent"); //Can be static since grandParent should be unique
        expect("org/jenkinsci/plugins/docker/workflow/declarative/declarativeDockerConfig")
                .inFolder(parent)
                .runFromRepo(false)
                .logContains("Docker Label is: parent_docker",
                        "Docker Run Additional Arguments are: ",
                        "Registry URL is: https://parent.registry",
                        "Registry Creds ID is: " + grandParentCred.getId()).go();
    }

    @Test
    void grandParentOverride() throws Exception {
        Folder grandParent = j.createProject(Folder.class);
        getFolderStore(grandParent).addCredentials(Domain.global(), grandParentCred);
        grandParent.addProperty(new FolderConfig("parent_docker", "-v /tmp:/tmp1:ro,z", "https://parent.registry", grandParentCred.getId()));
        Folder parent = grandParent.createProject(Folder.class, "testParent"); //Can be static since grandParent should be unique
        getFolderStore(parent).addCredentials(Domain.global(), folderCred);
        parent.addProperty(new FolderConfig("folder_docker", "-v /tmp:/tmp2:ro,z", "https://folder.registry", folderCred.getId()));

        expect("org/jenkinsci/plugins/docker/workflow/declarative/declarativeDockerConfig")
                .inFolder(parent)
                .runFromRepo(false)
                .logContains("Docker Label is: folder_docker",
                        "Docker Run Additional Arguments are: -v /tmp:/tmp2:ro,z",
                        "Registry URL is: https://folder.registry",
                        "Registry Creds ID is: " + folderCred.getId())
                .logNotContains("Docker Label is: parent_docker",
                        "Docker Run Additional Arguments are: -v /tmp:/tmp1:ro,z",
                        "Registry URL is: https://parent.registry",
                        "Registry Creds ID is: " + grandParentCred.getId()).go();
    }

    @Test
    void runsOnCorrectSlave() throws Exception {
        DockerTestUtil.assumeDocker();
        Slave s = j.createOnlineSlave();
        s.setLabelString("notthis");
        env(s).put("DOCKER_INDICATOR", "WRONG").set();
        s = j.createOnlineSlave();
        s.setLabelString("thisone");
        env(s).put("DOCKER_INDICATOR", "CORRECT").set();
        GlobalConfig.get().setDockerLabel("thisone");
        GlobalConfig.get().setRegistry(null);

        expect("org/jenkinsci/plugins/docker/workflow/declarative/agentDockerEnvTest").runFromRepo(false).logContains("Running on assumed Docker agent").go();

    }

    @Test
    void runsOnSpecifiedSlave() throws Exception {
        DockerTestUtil.assumeDocker();
        Slave s = j.createOnlineSlave();
        s.setLabelString("thisspec");
        env(s).put("DOCKER_INDICATOR", "SPECIFIED").set();
        s = j.createOnlineSlave();
        s.setLabelString("thisone");
        env(s).put("DOCKER_INDICATOR", "CORRECT").set();
        GlobalConfig.get().setDockerLabel("thisone");
        GlobalConfig.get().setRegistry(null);

        expect("org/jenkinsci/plugins/docker/workflow/declarative/agentDockerEnvSpecLabel").runFromRepo(false).logContains("Running on assumed Docker agent").go();

    }

    private CredentialsStore getFolderStore(Folder f) {
        Iterable<CredentialsStore> stores = CredentialsProvider.lookupStores(f);
        CredentialsStore folderStore = null;
        for (CredentialsStore s : stores) {
            if (s.getProvider() instanceof FolderCredentialsProvider && s.getContext() == f) {
                folderStore = s;
                break;
            }
        }
        return folderStore;
    }

}
