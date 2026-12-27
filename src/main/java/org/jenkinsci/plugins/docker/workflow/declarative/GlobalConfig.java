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
 *
 */

package org.jenkinsci.plugins.docker.workflow.declarative;

import com.google.inject.Inject;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.Util;
import hudson.model.Run;
import hudson.util.ListBoxModel;
import hudson.util.XStream2;
import java.io.File;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.GlobalConfiguration;
import jenkins.model.Jenkins;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.apache.commons.io.FileUtils;

import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.docker.commons.credentials.DockerRegistryEndpoint;
import org.jenkinsci.plugins.docker.workflow.client.ContainerClient;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * The system config.
 *
 * For example the system level {@link DockerLabelProvider}.
 */
@Extension @Symbol({"pipeline-model-docker", "pipeline-model"})
public class GlobalConfig extends GlobalConfiguration {

    private static final Logger LOGGER = Logger.getLogger(GlobalConfig.class.getName());

    private String dockerLabel;
    private String additionalRunArgs;
    private DockerRegistryEndpoint registry;
    private ContainerClient containerClient;

    public GlobalConfig() {
        String oldId = "org.jenkinsci.plugins.pipeline.modeldefinition.config.GlobalConfig";
        File oldConfigFile = new File(Jenkins.get().getRootDir(), oldId + ".xml");
        File newConfigFile = new File(Jenkins.get().getRootDir(), getId() + ".xml");
        if (oldConfigFile.exists() && !newConfigFile.exists()) {
            try {
                FileUtils.moveFile(oldConfigFile, newConfigFile);
                LOGGER.info("migrated " + oldConfigFile + " to " + newConfigFile);
            } catch (IOException x) {
                LOGGER.log(Level.WARNING, null, x);
            }
        }
        ((XStream2) getConfigFile().getXStream()).addCompatibilityAlias(oldId, GlobalConfig.class);
        load();
    }

    public String getDockerLabel() {
        return Util.fixEmpty(dockerLabel);
    }

    public String getAdditionalRunArgs() {
        return Util.fixNull(additionalRunArgs);
    }

    @DataBoundSetter
    public void setDockerLabel(String dockerLabel) {
        this.dockerLabel = dockerLabel;
    }

    @DataBoundSetter
    public void setAdditionalRunArgs(String additionalRunArgs) {
        this.additionalRunArgs = additionalRunArgs;
    }

    public DockerRegistryEndpoint getRegistry() {
        return registry;
    }

    @DataBoundSetter
    public void setRegistry(DockerRegistryEndpoint registry) {
        this.registry = registry;
    }

    /**
     * Returns the configured container client, defaulting to {@link ContainerClient#DOCKER} when unset.
     */
    @NonNull
    public ContainerClient getContainerClient() {
        return containerClient != null ? containerClient : ContainerClient.DOCKER;
    }

    @DataBoundSetter
    public void setContainerClient(@Nullable ContainerClient containerClient) {
        this.containerClient = containerClient;
    }

    public ListBoxModel doFillContainerClientItems() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        ListBoxModel items = new ListBoxModel();
        for (ContainerClient client : ContainerClient.values()) {
            items.add(client.getDisplayName(), client.name());
        }
        return items;
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) throws FormException {
        validateContainerClient(json);
        req.bindJSON(this, json);
        save();
        return true;
    }

    private static void validateContainerClient(JSONObject json) throws FormException {
        if (!json.has("containerClient")) {
            return;
        }
        Object raw = json.get("containerClient");
        if (raw == null || raw instanceof JSONNull) {
            return;
        }
        String value = raw.toString().trim();
        if (value.isEmpty()) {
            return;
        }
        for (ContainerClient client : ContainerClient.values()) {
            if (client.name().equals(value)) {
                return;
            }
        }
        throw new FormException("Unsupported container client: " + value, "containerClient");
    }

    public static GlobalConfig get() {
        return ExtensionList.lookup(GlobalConfiguration.class).get(GlobalConfig.class);
    }

    /**
     * Returns the globally configured container client, or {@link ContainerClient#DOCKER} when unavailable.
     */
    @NonNull
    public static ContainerClient currentContainerClient() {
        GlobalConfig config = get();
        return config != null ? config.getContainerClient() : ContainerClient.DOCKER;
    }

    @Extension(ordinal = -10000) //Last one to be asked
    public static final class GlobalConfigDockerPropertiesProvider extends DockerPropertiesProvider {
        @Inject
        GlobalConfig config;

        @Override
        public String getLabel(@Nullable Run run) {
            return config.getDockerLabel();
        }

        @Override
        public String getAdditionalRunArgs(@Nullable Run run) {
            return config.getAdditionalRunArgs();
        }

        @Override
        public String getRegistryUrl(@Nullable Run run) {
            var registry = config.getRegistry();
            if (registry != null) {
                String url = registry.getUrl();
                if (url != null && !url.isBlank()) {
                    return url;
                }
            }
            return null;
        }

        @Override
        public String getRegistryCredentialsId(@Nullable Run run) {
            var registry = config.getRegistry();
            if (registry != null) {
                String credentialsId = registry.getCredentialsId();
                if (credentialsId != null && !credentialsId.isBlank()) {
                    return credentialsId;
                }
            }
            return null;
        }
    }
}
