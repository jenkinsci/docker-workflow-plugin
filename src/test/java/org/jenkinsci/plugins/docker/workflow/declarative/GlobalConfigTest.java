/*
 * The MIT License
 *
 * Copyright (c) 2016, CloudBees, Inc.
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

import com.cloudbees.hudson.plugins.folder.Folder;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import hudson.ExtensionList;
import hudson.diagnosis.OldDataMonitor;
import hudson.model.Descriptor.FormException;
import java.util.Collections;
import java.util.List;
import net.sf.json.JSONObject;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlOption;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.html.HtmlSelect;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.jenkinsci.plugins.docker.commons.credentials.DockerRegistryEndpoint;
import org.jenkinsci.plugins.docker.workflow.client.ContainerClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;
import org.jvnet.hudson.test.recipes.LocalData;
import org.kohsuke.stapler.StaplerRequest2;

class GlobalConfigTest {

    @RegisterExtension
    private final JenkinsSessionExtension story = new JenkinsSessionExtension();

    @Issue("JENKINS-42027")
    @Test
    void globalConfigPersists() throws Throwable {
        story.then(r -> {
                GlobalConfig.get().setDockerLabel("config_docker");
                GlobalConfig.get().save();
            }
        );

        story.then(r -> assertEquals("config_docker", GlobalConfig.get().getDockerLabel())
        );
    }

    @Issue("https://github.com/jenkinsci/docker-workflow-plugin/pull/202#issuecomment-597156438")
    @LocalData
    @Test
    void oldPackages() throws Throwable {
        story.then(r -> {
            assertEquals("docker", GlobalConfig.get().getDockerLabel(), "GlobalConfig is translated");
            assertEquals("https://myreg/", GlobalConfig.get().getRegistry().getUrl());
            assertEquals("myreg", GlobalConfig.get().getRegistry().getCredentialsId());
            assertEquals(ContainerClient.DOCKER, GlobalConfig.get().getContainerClient());
            Folder d = r.jenkins.getItemByFullName("d", Folder.class);
            assertNotNull(d);
            FolderConfig c = d.getProperties().get(FolderConfig.class);
            assertNotNull(c, "FolderConfig is translated");
            assertEquals("dokker", c.getDockerLabel());
            assertEquals("https://yourreg/", c.getRegistry().getUrl());
            assertEquals("yourreg", c.getRegistry().getCredentialsId());
            assertEquals(Collections.emptySet(), ExtensionList.lookupSingleton(OldDataMonitor.class).getData().keySet(), "there is no old data");
        });
    }

    @Test
    void containerClientDefaultsAndHandlesNull() throws Throwable {
        story.then(r -> {
            GlobalConfig config = GlobalConfig.get();
            assertEquals(ContainerClient.DOCKER, config.getContainerClient());

            config.setContainerClient(ContainerClient.PODMAN);
            assertEquals(ContainerClient.PODMAN, config.getContainerClient());

            config.setContainerClient(ContainerClient.NERDCTL);
            assertEquals(ContainerClient.NERDCTL, config.getContainerClient());

            config.setContainerClient(ContainerClient.DOCKER);
            assertEquals(ContainerClient.DOCKER, config.getContainerClient());

            config.setContainerClient(ContainerClient.PODMAN);
            config.setContainerClient(null);
            assertEquals(ContainerClient.DOCKER, config.getContainerClient());
        });
    }

    @Test
    void containerClientPersistsAcrossRestart() throws Throwable {
        story.then(r -> {
            GlobalConfig config = GlobalConfig.get();
            config.setDockerLabel("build_agent");
            config.setAdditionalRunArgs("--cpus=2");
            config.setRegistry(new DockerRegistryEndpoint("https://registry.example.com/", "reg-creds"));
            config.setContainerClient(ContainerClient.PODMAN);
            config.save();
        });

        story.then(r -> {
            assertPreservedConfig(GlobalConfig.get(), ContainerClient.PODMAN);

            GlobalConfig.get().setContainerClient(ContainerClient.NERDCTL);
            GlobalConfig.get().save();
        });

        story.then(r -> {
            assertPreservedConfig(GlobalConfig.get(), ContainerClient.NERDCTL);

            GlobalConfig.get().setContainerClient(ContainerClient.DOCKER);
            GlobalConfig.get().save();
        });

        story.then(r -> assertPreservedConfig(GlobalConfig.get(), ContainerClient.DOCKER));
    }

    @Test
    void containerClientFormRoundTrip() throws Throwable {
        story.then(r -> {
            CredentialsProvider.lookupStores(r.jenkins).iterator().next().addCredentials(
                    Domain.global(),
                    new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "reg-creds", null, "user", "pass"));
            GlobalConfig config = GlobalConfig.get();
            config.setDockerLabel("build_agent");
            config.setAdditionalRunArgs("--cpus=2");
            config.setRegistry(new DockerRegistryEndpoint("https://registry.example.com/", "reg-creds"));
            config.save();

            HtmlPage page = r.createWebClient().goTo("configure");
            HtmlForm form = page.getFormByName("config");
            HtmlSelect select = form.getSelectByName("_.containerClient");

            assertEquals(
                    List.of("DOCKER", "PODMAN", "NERDCTL"),
                    select.getOptions().stream().map(HtmlOption::getValueAttribute).toList());
            assertEquals(
                    List.of("Docker", "Podman", "nerdctl"),
                    select.getOptions().stream().map(HtmlOption::getText).toList());
            assertEquals(List.of("DOCKER"), select.getSelectedOptions().stream().map(HtmlOption::getValueAttribute).toList());

            select.setSelectedAttribute("PODMAN", true);
            r.submit(form);
            assertPreservedConfig(GlobalConfig.get(), ContainerClient.PODMAN);

            page = r.createWebClient().goTo("configure");
            form = page.getFormByName("config");
            select = form.getSelectByName("_.containerClient");
            assertEquals(List.of("PODMAN"), select.getSelectedOptions().stream().map(HtmlOption::getValueAttribute).toList());

            select.setSelectedAttribute("NERDCTL", true);
            r.submit(form);
            assertPreservedConfig(GlobalConfig.get(), ContainerClient.NERDCTL);

            page = r.createWebClient().goTo("configure");
            form = page.getFormByName("config");
            select = form.getSelectByName("_.containerClient");
            assertEquals(List.of("NERDCTL"), select.getSelectedOptions().stream().map(HtmlOption::getValueAttribute).toList());

            select.setSelectedAttribute("DOCKER", true);
            r.submit(form);
            assertPreservedConfig(GlobalConfig.get(), ContainerClient.DOCKER);

            page = r.createWebClient().goTo("configure");
            select = page.getFormByName("config").getSelectByName("_.containerClient");
            assertEquals(List.of("DOCKER"), select.getSelectedOptions().stream().map(HtmlOption::getValueAttribute).toList());
        });
    }

    @Test
    void invalidContainerClientRejectedWithoutOverwriting() throws Throwable {
        story.then(r -> {
            GlobalConfig config = GlobalConfig.get();
            config.setDockerLabel("build_agent");
            config.setAdditionalRunArgs("--cpus=2");
            config.setRegistry(new DockerRegistryEndpoint("https://registry.example.com/", "reg-creds"));
            config.setContainerClient(ContainerClient.PODMAN);
            config.save();

            for (String invalid : List.of("bash", "docker && id", "unknown", "podman")) {
                JSONObject json = new JSONObject();
                json.put("dockerLabel", "should-not-save");
                json.put("containerClient", invalid);
                assertThrows(FormException.class, () -> config.configure((StaplerRequest2) null, json), "rejected: " + invalid);
                assertPreservedConfig(config, ContainerClient.PODMAN);
            }
        });

        story.then(r -> assertPreservedConfig(GlobalConfig.get(), ContainerClient.PODMAN));
    }

    private static void assertPreservedConfig(GlobalConfig config, ContainerClient expectedClient) {
        assertEquals(expectedClient, config.getContainerClient());
        assertEquals("build_agent", config.getDockerLabel());
        assertEquals("--cpus=2", config.getAdditionalRunArgs());
        assertEquals("https://registry.example.com/", config.getRegistry().getUrl());
        assertEquals("reg-creds", config.getRegistry().getCredentialsId());
    }

}
