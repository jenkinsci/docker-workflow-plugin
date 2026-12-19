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

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import com.cloudbees.hudson.plugins.folder.AbstractFolderProperty;
import com.cloudbees.hudson.plugins.folder.AbstractFolderPropertyDescriptor;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.Items;
import hudson.model.Job;
import hudson.model.Run;

import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.docker.commons.credentials.DockerRegistryEndpoint;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * Provides folder level configuration.
 */
public class FolderConfig extends AbstractFolderProperty<AbstractFolder<?>> {
    private String dockerLabel;
    private String additionalRunArgs;
    private DockerRegistryEndpoint registry;

    @DataBoundConstructor
    public FolderConfig() {
    }

    /**
     * For testing
     *
     * @param dockerLabel the docker label to use
     * @param url The registry URL
     * @param creds the registry credentials ID
     */
    public FolderConfig(String dockerLabel, String url, String creds) {
        this(dockerLabel, null, url, creds);
    }

    /**
     * For testing
     *
     * @param dockerLabel the docker label to use
     * @param additionalRunArgs extra {@code docker run} arguments
     * @param url The registry URL
     * @param creds the registry credentials ID
     */
    public FolderConfig(String dockerLabel, String additionalRunArgs, String url, String creds) {
        this.dockerLabel = dockerLabel;
        this.additionalRunArgs = additionalRunArgs;
        this.registry = new DockerRegistryEndpoint(url, creds);
    }

    public String getDockerLabel() {
        return dockerLabel;
    }

    public String getAdditionalRunArgs() {
        return Util.fixNull(additionalRunArgs);
    }

    @DataBoundSetter
    public void setDockerLabel(String dockerLabel) {
        this.dockerLabel = dockerLabel;
    }

    @DataBoundSetter
    public void setAdditionalRunArgs(String additionalArgs) {
        this.additionalRunArgs = additionalArgs;
    }

    public DockerRegistryEndpoint getRegistry() {
        return registry;
    }

    @DataBoundSetter
    public void setRegistry(DockerRegistryEndpoint registry) {
        this.registry = registry;
    }

    @Extension @Symbol({"pipeline-model-docker", "pipeline-model"})
    public static class DescriptorImpl extends AbstractFolderPropertyDescriptor {

        public DescriptorImpl() {
            Items.XSTREAM2.addCompatibilityAlias("org.jenkinsci.plugins.pipeline.modeldefinition.config.FolderConfig", FolderConfig.class);
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.PipelineModelDefinition_DisplayName();
        }
    }

    @Extension(ordinal = 10000) //First to be asked
    public static class FolderDockerPropertiesProvider extends DockerPropertiesProvider {

        @Override
        public String getLabel(@Nullable Run run) {
            if (run != null) {
                Job job = run.getParent();
                ItemGroup parent = job.getParent();
                while (parent != null) {

                    if (parent instanceof AbstractFolder) {
                        AbstractFolder folder = (AbstractFolder) parent;
                        FolderConfig config = (FolderConfig) folder.getProperties().get(FolderConfig.class);
                        if (config != null) {
                            String label = config.getDockerLabel();
                            if (label != null && !label.isBlank()) {
                                return label;
                            }
                        }
                    }

                    if (parent instanceof Item) {
                        parent = ((Item) parent).getParent();
                    } else {
                        parent = null;
                    }
                }
            }
            return null;
        }

        @Override
        public String getAdditionalRunArgs(@Nullable Run run) {
            if (run != null) {
                Job job = run.getParent();
                ItemGroup parent = job.getParent();
                while (parent != null) {

                    if (parent instanceof AbstractFolder) {
                        AbstractFolder folder = (AbstractFolder) parent;
                        FolderConfig config = (FolderConfig) folder.getProperties().get(FolderConfig.class);
                        if (config != null) {
                            String additionalRunArgs = config.getAdditionalRunArgs();
                            if (additionalRunArgs != null && !additionalRunArgs.isBlank()) {
                                return additionalRunArgs;
                            }
                        }
                    }

                    if (parent instanceof Item) {
                        parent = ((Item) parent).getParent();
                    } else {
                        parent = null;
                    }
                }
            }
            return "";
        }

        @Override
        public String getRegistryUrl(@Nullable Run run) {
            if (run != null) {
                Job job = run.getParent();
                ItemGroup parent = job.getParent();
                while (parent != null) {

                    if (parent instanceof AbstractFolder) {
                        AbstractFolder folder = (AbstractFolder) parent;
                        FolderConfig config = (FolderConfig) folder.getProperties().get(FolderConfig.class);
                        if (config != null) {
                            DockerRegistryEndpoint registry = config.getRegistry();
                            if (registry != null) {
                                String url = registry.getUrl();
                                if (url != null && !url.isBlank()) {
                                    return url;
                                }
                            }
                        }
                    }

                    if (parent instanceof Item) {
                        parent = ((Item) parent).getParent();
                    } else {
                        parent = null;
                    }
                }
            }
            return null;
        }

        @Override
        public String getRegistryCredentialsId(@Nullable Run run) {
            if (run != null) {
                Job job = run.getParent();
                ItemGroup parent = job.getParent();
                while (parent != null) {

                    if (parent instanceof AbstractFolder) {
                        AbstractFolder folder = (AbstractFolder) parent;
                        FolderConfig config = (FolderConfig) folder.getProperties().get(FolderConfig.class);
                        if (config != null) {
                            DockerRegistryEndpoint registry = config.getRegistry();
                            if (registry != null) {
                                String credentialsId = registry.getCredentialsId();
                                if (credentialsId != null && !credentialsId.isBlank()) {
                                    return credentialsId;
                                }
                            }
                        }
                    }

                    if (parent instanceof Item) {
                        parent = ((Item) parent).getParent();
                    } else {
                        parent = null;
                    }
                }
            }
            return null;
        }
    }
}
