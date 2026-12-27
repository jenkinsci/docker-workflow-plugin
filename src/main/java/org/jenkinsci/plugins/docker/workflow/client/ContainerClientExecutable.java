/*
 * The MIT License
 *
 * Copyright (c) 2026, Jenkins contributors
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
package org.jenkinsci.plugins.docker.workflow.client;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.Util;
import hudson.model.Node;
import hudson.model.TaskListener;
import java.io.IOException;
import org.jenkinsci.plugins.docker.commons.tools.DockerTool;

/**
 * Resolves the effective container client executable without reading global configuration.
 */
public final class ContainerClientExecutable {

    private ContainerClientExecutable() {
    }

    /**
     * Resolves the executable for the given tool installation and selected container client.
     *
     * <p>An explicit, non-empty {@code toolName} takes precedence over {@code client} and delegates
     * to {@link DockerTool#getExecutable(String, Node, TaskListener, EnvVars)}.
     * When {@code toolName} is {@code null} or blank, {@code null} and {@link ContainerClient#DOCKER}
     * delegate to {@code DockerTool.getExecutable(null, ...)} to preserve default overrides, while
     * alternative clients return their configured executable name directly.
     */
    @NonNull
    public static String resolve(
            @CheckForNull ContainerClient client,
            @CheckForNull String toolName,
            @CheckForNull Node node,
            @CheckForNull TaskListener listener,
            @CheckForNull EnvVars env)
            throws IOException, InterruptedException {
        if (Util.fixEmptyAndTrim(toolName) != null) {
            return DockerTool.getExecutable(toolName, node, listener, env);
        }
        ContainerClient effectiveClient = client != null ? client : ContainerClient.DOCKER;
        if (effectiveClient == ContainerClient.DOCKER) {
            return DockerTool.getExecutable(null, node, listener, env);
        }
        return effectiveClient.getExecutable();
    }
}
