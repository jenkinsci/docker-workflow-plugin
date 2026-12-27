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

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Supported container client executables.
 */
public enum ContainerClient {
    DOCKER("docker", "Docker"),
    PODMAN("podman", "Podman"),
    NERDCTL("nerdctl", "nerdctl");

    private final @NonNull String executable;
    private final @NonNull String displayName;

    ContainerClient(@NonNull String executable, @NonNull String displayName) {
        this.executable = executable;
        this.displayName = displayName;
    }

    /**
     * Returns the exact CLI executable name for this client.
     */
    @NonNull
    public String getExecutable() {
        return executable;
    }

    /**
     * Returns the label shown in configuration UI dropdowns.
     */
    @NonNull
    public String getDisplayName() {
        return displayName;
    }
}
