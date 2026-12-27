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

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import hudson.Util;
import hudson.model.Run;

import org.jenkinsci.plugins.docker.workflow.client.ContainerClient;
import org.jenkinsci.plugins.pipeline.modeldefinition.agent.impl.Label;
import org.jenkinsci.plugins.pipeline.modeldefinition.withscript.WithScriptScript;
import org.jenkinsci.plugins.scriptsecurity.sandbox.whitelists.Whitelisted;
import org.jenkinsci.plugins.workflow.cps.CpsFlowExecution;
import org.jenkinsci.plugins.workflow.cps.CpsScript;
import org.jenkinsci.plugins.workflow.cps.CpsThread;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

import java.io.IOException;
import java.io.Serializable;
import java.util.Collections;

/**
 * @see org.jenkinsci.plugins.docker.workflow.declarative.DockerLabelProvider
 */
public class DeclarativeDockerUtils {
    private static final String DEFAULT_REGISTRY = "https://index.docker.io/v1/";

    private static Run<?,?> currentRun() {
        try {
            CpsThread t = CpsThread.current();
            if (t != null) {
                CpsFlowExecution e = t.getExecution();
                if (e != null) {
                    FlowExecutionOwner o = e.getOwner();
                    if (o != null && o.getExecutable() instanceof Run) {
                        return (Run)o.getExecutable();
                    }
                }
            }

            return null;
        } catch (IOException i) {
            return null;
        }
    }

    @Whitelisted
    public static String getLabel() {
        return getLabel(null);
    }

    @Whitelisted
    public static String getLabel(@Nullable String override) {
        if (override != null && !override.isBlank()) {
            return override;
        } else {
            Run<?,?> r = currentRun();
            for (DockerPropertiesProvider provider : DockerPropertiesProvider.all()) {
                String label = provider.getLabel(r);
                if (label != null && !label.isBlank()) {
                    return label;
                }
            }
        }
        return null;
    }

    @Whitelisted
    public static String getAdditionalRunArgs() {
        return getAdditionalRunArgs(null);
    }

    @Whitelisted
    public static String getAdditionalRunArgs(@Nullable String override) {
        if (override != null && !override.isBlank()) {
            return override;
        } else {
            return additionalRunArgsFor(currentRun());
        }
    }

    /**
     * The extra {@code docker run} arguments configured for this build's folders or globally, or an empty string.
     */
    @Restricted(NoExternalUse.class)
    public static @NonNull String additionalRunArgsFor(@CheckForNull Run<?,?> r) {
        for (DockerPropertiesProvider provider : DockerPropertiesProvider.all()) {
            String additionalRunArgs = provider.getAdditionalRunArgs(r);
            if (additionalRunArgs != null && !additionalRunArgs.isBlank()) {
                return additionalRunArgs.trim();
            }
        }
        return "";
    }

    @Whitelisted
    public static WithScriptScript<?> getLabelScript(AbstractDockerAgent<?> describable, CpsScript script) throws Exception {
        String targetLabel = getLabel(describable.getLabel());
        Label l = (Label) Label.DescriptorImpl.instanceForName("label", Collections.singletonMap("label", targetLabel));
        l.copyFlags(describable);
        l.setCustomWorkspace(describable.getCustomWorkspace());
        return l.getScript(script);
        
    }

    @Whitelisted
    public static String getRegistryUrl() {
        return getRegistryUrl(null);
    }

    @Whitelisted
    public static String getRegistryUrl(@Nullable String override) {
        if (override != null && !override.isBlank()) {
            return override;
        } else {
            Run<?,?> r = currentRun();
            for (DockerPropertiesProvider provider : DockerPropertiesProvider.all()) {
                String url = provider.getRegistryUrl(r);
                if (url != null && !url.isBlank()) {
                    return url;
                }
            }
        }
        return null;
    }

    @Whitelisted
    public static String getRegistryCredentialsId() {
        return getRegistryCredentialsId(null);
    }

    /**
     * Returns the allowlisted container client executable name ({@code docker}, {@code podman}, or {@code nerdctl})
     * for Groovy Pipeline scripts. When {@code toolName} is non-blank, {@code docker} is returned to preserve
     * {@code docker.withTool(...)} and named {@code DockerTool} precedence.
     */
    @Whitelisted
    @NonNull
    public static String getClientExecutable(@CheckForNull String toolName) {
        if (Util.fixEmptyAndTrim(toolName) != null) {
            return ContainerClient.DOCKER.getExecutable();
        }
        return GlobalConfig.currentContainerClient().getExecutable();
    }

    @Whitelisted
    public static String getRegistryCredentialsId(@Nullable String override) {
        if (override != null && !override.isBlank()) {
            return override;
        } else {
            Run<?,?> r = currentRun();
            for (DockerPropertiesProvider provider : DockerPropertiesProvider.all()) {
                String id = provider.getRegistryCredentialsId(r);
                if (id != null && !id.isBlank()) {
                    return id;
                }
            }
            return null;
        }
    }
    public static class DockerRegistry implements Serializable {
        public String registry;
        public String credential;

        public DockerRegistry(String registry, String creds){
            if (registry != null) {
                this.registry = registry;
            } else {
                this.registry = DEFAULT_REGISTRY;
            }
            this.credential = creds;
        }

        public boolean hasData(){
            return credential != null || !registry.equals(DEFAULT_REGISTRY);
        }

        public static DockerRegistry build(String dockerHub, String creds){
            String url = getRegistryUrl(dockerHub);
            if ((creds == null || creds.isBlank()) && dockerHub != null && !dockerHub.isBlank() && !dockerHub.equals(getRegistryUrl(null))) {
                // An explicit registry other than the configured one must not be sent the configured registry's credentials.
                return new DockerRegistry(url, null);
            }
            return new DockerRegistry(url, getRegistryCredentialsId(creds));
        }
    }
}
