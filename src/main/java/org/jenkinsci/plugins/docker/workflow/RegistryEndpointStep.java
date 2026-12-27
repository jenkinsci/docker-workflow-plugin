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

import com.google.common.collect.ImmutableSet;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.Extension;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.model.Node;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.docker.commons.credentials.DockerRegistryEndpoint;
import org.jenkinsci.plugins.docker.commons.credentials.KeyMaterial2;
import org.jenkinsci.plugins.docker.commons.credentials.KeyMaterialFactory;
import org.jenkinsci.plugins.docker.workflow.client.ContainerClientExecutable;
import org.jenkinsci.plugins.docker.workflow.declarative.GlobalConfig;
import org.jenkinsci.plugins.structs.describable.CustomDescribableModel;
import org.jenkinsci.plugins.structs.describable.UninstantiatedDescribable;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

public class RegistryEndpointStep extends Step {

    private static final Logger LOGGER = Logger.getLogger(RegistryEndpointStep.class.getName());
    
    private final @NonNull DockerRegistryEndpoint registry;
    private @CheckForNull String toolName;

    @DataBoundConstructor public RegistryEndpointStep(@NonNull DockerRegistryEndpoint registry) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");;
    }

    @NonNull
    public DockerRegistryEndpoint getRegistry() {
        return registry;
    }

    @CheckForNull
    public String getToolName() {
        return toolName;
    }

    @DataBoundSetter public void setToolName(String toolName) {
        this.toolName = Util.fixEmpty(toolName);
    }

    @Override public StepExecution start(StepContext context) throws Exception {
        return new Execution2(this, context);
    }

    private static final class Execution2 extends AbstractEndpointStepExecution2 {

        private static final long serialVersionUID = 1;

        private transient RegistryEndpointStep step;

        Execution2(RegistryEndpointStep step, StepContext context) {
            super(context);
            this.step = step;
        }

        @Override protected KeyMaterialFactory newKeyMaterialFactory() throws IOException, InterruptedException {
            TaskListener listener = getContext().get(TaskListener.class);
            EnvVars envVars = getContext().get(EnvVars.class);
            String executable = ContainerClientExecutable.resolve(
                    GlobalConfig.currentContainerClient(),
                    step.toolName,
                    getContext().get(Node.class),
                    listener,
                    envVars);
            FilePath workspace = getContext().get(FilePath.class);
            Launcher launcher = getContext().get(Launcher.class);
            if (Util.fixEmptyAndTrim(step.toolName) == null && launcher.isUnix()) {
                // The agent looks up a bare command in its own PATH, not the build's, which is where tools { dockerTool 'x' } puts docker.
                String onPath = findOnPath(workspace, envVars.get("PATH"), executable);
                if (onPath != null) {
                    executable = onPath;
                }
            }
            return step.registry.newKeyMaterialFactory(getContext().get(Run.class), workspace, launcher, envVars, listener, executable);
        }

        /**
         * docker-commons gives each withDockerRegistry block a fresh DOCKER_CONFIG without any auths, so a nested block
         * would lose the login of the enclosing one. Carry the enclosing block's auths over to keep both usable.
         */
        @Override protected void materialized(KeyMaterial2 material) throws IOException, InterruptedException {
            String outer = getContext().get(EnvVars.class).get("DOCKER_CONFIG");
            String inner = material.env().get("DOCKER_CONFIG");
            FilePath workspace = getContext().get(FilePath.class);
            if (outer == null || inner == null || outer.equals(inner) || workspace == null) {
                return;
            }
            FilePath outerDir = new FilePath(workspace.getChannel(), outer);
            FilePath innerDir = new FilePath(workspace.getChannel(), inner);
            // Only a config written by an enclosing withDockerRegistry, which lives next to ours; never a user's own DOCKER_CONFIG.
            FilePath outerParent = outerDir.getParent();
            if (outerParent == null || !outerParent.equals(innerDir.getParent())) {
                return;
            }
            try {
                copyAuths(outerDir.child("config.json"), innerDir.child("config.json"));
            } catch (IOException | RuntimeException x) {
                LOGGER.log(Level.WARNING, "could not carry over the enclosing registry login", x);
            }
        }

        static @CheckForNull String findOnPath(@NonNull FilePath workspace, @CheckForNull String path, @NonNull String command) throws IOException, InterruptedException {
            if (path == null || command.contains("/")) {
                return null;
            }
            for (String dir : path.split(":")) {
                if (!dir.startsWith("/")) {
                    continue;
                }
                FilePath candidate = new FilePath(workspace.getChannel(), dir).child(command);
                if (candidate.exists() && !candidate.isDirectory()) {
                    return candidate.getRemote();
                }
            }
            return null;
        }

    }

    /** Adds the auths of {@code from} that {@code to} does not have yet. */
    static void copyAuths(@NonNull FilePath from, @NonNull FilePath to) throws IOException, InterruptedException {
        if (!from.exists()) {
            return;
        }
        JSONObject fromAuths = JSONObject.fromObject(from.readToString()).optJSONObject("auths");
        if (fromAuths == null || fromAuths.isEmpty()) {
            return;
        }
        JSONObject toJson = to.exists() ? JSONObject.fromObject(to.readToString()) : new JSONObject();
        JSONObject toAuths = toJson.optJSONObject("auths");
        if (toAuths == null) {
            toAuths = new JSONObject();
        }
        for (Object o : fromAuths.entrySet()) {
            Map.Entry<?, ?> entry = (Map.Entry<?, ?>) o;
            String key = (String) entry.getKey();
            if (!toAuths.containsKey(key)) {
                toAuths.put(key, entry.getValue());
            }
        }
        toJson.put("auths", toAuths);
        to.write(toJson.toString(), "UTF-8");
    }

    /** @deprecated only here for binary compatibility */
    @Deprecated
    public static class Execution extends AbstractEndpointStepExecution {

        private static final long serialVersionUID = 1;

    }

    @Extension public static class DescriptorImpl extends StepDescriptor implements CustomDescribableModel {

        @Override public String getFunctionName() {
            return "withDockerRegistry";
        }

        @NonNull
        @Override public String getDisplayName() {
            return "Sets up Docker registry endpoint";
        }

        @Override public boolean takesImplicitBlockArgument() {
            return true;
        }

        @Override public boolean isAdvanced() {
            return true;
        }

        @Override public Map<String, Object> customInstantiate(Map<String, Object> arguments) {
            arguments = new HashMap<>(arguments);
            if (arguments.containsKey("url") || arguments.containsKey("credentialsId")) {
                if (arguments.containsKey("registry")) {
                    throw new IllegalArgumentException("cannot mix url/credentialsId with registry");
                }
                arguments.put("registry", new DockerRegistryEndpoint((String) arguments.remove("url"), (String) arguments.remove("credentialsId")));
            } else if (!arguments.containsKey("registry")) {
                throw new IllegalArgumentException("must specify url/credentialsId (or registry)");
            }
            return arguments;
        }

        @Override public UninstantiatedDescribable customUninstantiate(UninstantiatedDescribable ud) {
            Object registry = ud.getArguments().get("registry");
            if (registry instanceof UninstantiatedDescribable) {
                Map<String, Object> arguments = new TreeMap<>(ud.getArguments());
                arguments.remove("registry");
                arguments.putAll(((UninstantiatedDescribable) registry).getArguments());
                return ud.withArguments(arguments);
            }
            return ud;
        }

        @SuppressWarnings("unchecked")
        @Override public Set<? extends Class<?>> getRequiredContext() {
            return ImmutableSet.of(TaskListener.class, EnvVars.class, Node.class, Run.class, FilePath.class, Launcher.class);
        }

    }

}
