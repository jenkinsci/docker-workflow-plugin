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
package org.jenkinsci.plugins.docker.workflow

/**
 * Do not copy this idiom unless you fully understand the consequences.
 */
class Docker implements Serializable {

    private org.jenkinsci.plugins.workflow.cps.CpsScript script

    public Docker(org.jenkinsci.plugins.workflow.cps.CpsScript script) {
        this.script = script
    }

    public <V> V withRegistry(String url, String credentialsId = null, Closure<V> body) {
        node {
            // An empty value unsets the variable, so a null url means Docker Hub rather than the literal string "null".
            script.withEnv(["DOCKER_REGISTRY_URL=${url ?: ''}"]) {
                script.withDockerRegistry(url: url, credentialsId: credentialsId, toolName: script.env.DOCKER_TOOL_NAME) {
                    body()
                }
            }
        }
    }

    public <V> V withServer(String uri, String credentialsId = null, Closure<V> body) {
        node {
            script.withDockerServer([uri: uri, credentialsId: credentialsId]) {
                body()
            }
        }
    }

    public <V> V withTool(String toolName, Closure<V> body) {
        node {
            def home = script.tool name: toolName, type: 'org.jenkinsci.plugins.docker.commons.tools.DockerTool'
            // Installers such as the static docker-*.tgz put the binary in the tool home itself rather than in bin/.
            script.withEnv(["PATH=${home}/bin:${home}:${script.env.PATH}", "DOCKER_TOOL_NAME=${toolName}"]) {
                body()
            }
        }
    }

    private <V> V node(Closure<V> body) {
        if (script.env.NODE_NAME != null) {
            // Already inside a node block.
            body()
        } else {
            script.node {
                body()
            }
        }
    }

    public Image image(String id) {
        new Image(this, id)
    }

    private Object shell(boolean isUnix, Object args) {
        isUnix ? script.sh(args) : script.bat(args)
    }

    String asEnv(boolean isUnix, String var) {
        isUnix ? "\$${var}" : "%${var}%"
    }

    // bat echoes each command into its output, so prefix scripts whose stdout we return with @ to keep cmd quiet.
    String noEcho(boolean isUnix) {
        isUnix ? '' : '@'
    }

    private String clientExecutable() {
        org.jenkinsci.plugins.docker.workflow.declarative.DeclarativeDockerUtils.getClientExecutable(script.env.DOCKER_TOOL_NAME)
    }

    public Image build(String image, String args = '.') {
        check(image)
        node {
            def isUnix = script.isUnix()
            def client = clientExecutable()
            def commandLine = client + ' build -t "' + asEnv(isUnix, 'JD_IMAGE') + '" ' + args
            script.withEnv(["JD_IMAGE=${image}"]) {
                shell(isUnix, commandLine)
            }
            this.image(image)
        }
    }

    @com.cloudbees.groovy.cps.NonCPS
    private static void check(String id) {
        org.jenkinsci.plugins.docker.commons.credentials.ImageNameValidator.checkUserAndRepo(id)
    }

    public static class Image implements Serializable {

        private final Docker docker;
        public final String id;
        private ImageNameTokens parsedId;

        private Image(Docker docker, String id) {
            check(id)
            this.docker = docker
            this.id = id
            this.parsedId = new ImageNameTokens(id)
        }

        private String toQualifiedImageName(String imageName) {
            def endpoint = new org.jenkinsci.plugins.docker.commons.credentials.DockerRegistryEndpoint(docker.script.env.DOCKER_REGISTRY_URL, null)
            if (endpoint.url != null && namesRegistry(imageName) && ['index.docker.io', 'registry-1.docker.io', 'registry.hub.docker.com', 'docker.io'].contains(endpoint.effectiveUrl.host)) {
                // Docker Hub has no repositories like index.docker.io/quay.io/foo, so an image that already names
                // its registry is used as is. Other registries may be pull-through mirrors of such paths.
                return imageName
            }
            return endpoint.imageName(imageName)
        }

        // Same rule docker uses: a first path component with a dot or a port, or localhost, is a registry host.
        private static boolean namesRegistry(String imageName) {
            int slash = imageName.indexOf('/')
            if (slash < 0) {
                return false
            }
            String first = imageName.substring(0, slash)
            return first.contains('.') || first.contains(':') || first == 'localhost'
        }

        public String imageName() {
            return toQualifiedImageName(id)
        }

        public <V> V inside(String args = '', Closure<V> body) {
            docker.node {
                def toRun = imageName()
                def isUnix = docker.script.isUnix()
                def client = docker.clientExecutable()
                docker.script.withEnv(["JD_ID=${id}", "JD_TO_RUN=${toRun}"]) {
                    if (toRun != id && docker.shell(isUnix, [script: client + ' image inspect -f . "' + docker.asEnv(isUnix, 'JD_ID') + '"', returnStatus: true]) == 0) {
                        // Can run it without registry prefix, because it was locally built.
                        toRun = id
                    } else {
                        if (docker.shell(isUnix, [script: client + ' image inspect -f . "' + docker.asEnv(isUnix, 'JD_TO_RUN') + '"', returnStatus: true]) != 0) {
                            // Not yet present locally.
                            // withDockerContainer requires the image to be available locally, since its start phase is not a durable task.
                            pullWithClient(false, client)
                        }
                    }
                }
                docker.script.withDockerContainer(image: toRun, args: args, toolName: docker.script.env.DOCKER_TOOL_NAME) {
                    body()
                }
            }
        }

        public void pull(boolean quiet = false) {
            docker.node {
                pullWithClient(quiet, docker.clientExecutable())
            }
        }

        private void pullWithClient(boolean quiet, String client) {
            def toPull = imageName()
            def isUnix = docker.script.isUnix()
            docker.script.withEnv(["JD_TO_PULL=${toPull}"]) {
                docker.shell(isUnix, client + ' pull ' + (quiet ? '-q ' : '') + '"' + docker.asEnv(isUnix, 'JD_TO_PULL') + '"')
            }
        }

        public boolean exists() {
            docker.node {
                def toCheck = imageName()
                def isUnix = docker.script.isUnix()
                def client = docker.clientExecutable()
                docker.script.withEnv(["JD_ID=${id}", "JD_TO_CHECK=${toCheck}"]) {
                    docker.shell(isUnix, [script: client + ' image inspect -f . "' + docker.asEnv(isUnix, 'JD_TO_CHECK') + '"', returnStatus: true]) == 0 ||
                        // Also accept a locally built image without the registry prefix, as inside() does.
                        (toCheck != id && docker.shell(isUnix, [script: client + ' image inspect -f . "' + docker.asEnv(isUnix, 'JD_ID') + '"', returnStatus: true]) == 0)
                }
            }
        }

        public void remove(boolean force = false) {
            docker.node {
                def toRemove = imageName()
                def isUnix = docker.script.isUnix()
                def client = docker.clientExecutable()
                docker.script.withEnv(["JD_ID=${id}", "JD_TO_REMOVE=${toRemove}"]) {
                    def name = 'JD_TO_REMOVE'
                    if (toRemove != id && docker.shell(isUnix, [script: client + ' image inspect -f . "' + docker.asEnv(isUnix, 'JD_TO_REMOVE') + '"', returnStatus: true]) != 0) {
                        // Locally built, so only known without the registry prefix, as in exists().
                        name = 'JD_ID'
                    }
                    docker.shell(isUnix, client + ' rmi' + (force ? ' -f' : '') + ' "' + docker.asEnv(isUnix, name) + '"')
                }
            }
        }

        public Container run(String args = '', String command = "") {
            docker.node {
                def isUnix = docker.script.isUnix()
                def client = docker.clientExecutable()
                def toRun = imageName()
                if (toRun != id) {
                    docker.script.withEnv(["JD_ID=${id}"]) {
                        if (docker.shell(isUnix, [script: client + ' image inspect -f . "' + docker.asEnv(isUnix, 'JD_ID') + '"', returnStatus: true]) == 0) {
                            // Can run it without registry prefix, because it was locally built.
                            toRun = id
                        }
                    }
                }
                def container = docker.shell(isUnix, [script: docker.noEcho(isUnix) + "${client} run -d${args != '' ? ' ' + args : ''} ${toRun}${command != '' ? ' ' + command : ''}", returnStdout: true]).trim()
                new Container(docker, container, isUnix, client)
            }
        }

        public <V> V withRun(String args = '', String command = "", Closure<V> body) {
            docker.node {
                Container c = run(args, command)
                try {
                    body.call(c)
                } finally {
                    c.stop()
                }
            }
        }

        public void tag(String tagName = parsedId.tag, boolean force = true, String imageName = parsedId.userAndRepo) {
            docker.node {
                tagWithClient(tagName, force, imageName, docker.clientExecutable())
            }
        }

        private String tagWithClient(String tagName, boolean force, String imageName, String client) {
            check(imageName + ':' + tagName)
            def taggedImageName = toQualifiedImageName(imageName + ':' + tagName)
            def isUnix = docker.script.isUnix()
            // the imageName parameter hides the imageName() method here
            def source = this.imageName()
            docker.script.withEnv(["JD_ID=${id}"]) {
                if (source != id && docker.shell(isUnix, [script: client + ' image inspect -f . "' + docker.asEnv(isUnix, 'JD_ID') + '"', returnStatus: true]) == 0) {
                    // Built locally without the registry prefix, as in inside().
                    source = id
                }
            }
            docker.script.withEnv(["JD_ID=${source}", "JD_TAGGED_IMAGE_NAME=${taggedImageName}"]) {
                docker.shell(isUnix, client + ' tag "' + docker.asEnv(isUnix, 'JD_ID') + '" "' + docker.asEnv(isUnix, 'JD_TAGGED_IMAGE_NAME') + '"')
            }
            return taggedImageName;
        }

        public void push(String tagName = parsedId.tag, boolean force = true, String imageName = parsedId.userAndRepo) {
            docker.node {
                def client = docker.clientExecutable()
                // The image may have already been tagged, so the tagging may be a no-op.
                // That's ok since tagging is cheap.
                def taggedImageName = tagWithClient(tagName, force, imageName, client)
                def isUnix = docker.script.isUnix()
                docker.script.withEnv(["JD_TAGGED_IMAGE_NAME=${taggedImageName}"]) {
                    docker.shell(isUnix, client + ' push "' + docker.asEnv(isUnix, 'JD_TAGGED_IMAGE_NAME') + '"')
                }
            }
        }

    }

    public static class Container implements Serializable {

        private final Docker docker;
        private final boolean isUnix;
        public final String id;
        /** Null for containers serialized before client selection existed. */
        private final String clientExecutable;

        private Container(Docker docker, String id, boolean isUnix, String clientExecutable = null) {
            this.docker = docker
            this.id = id
            this.isUnix = isUnix;
            this.clientExecutable = clientExecutable;
        }

        private String executable() {
            clientExecutable ?: 'docker'
        }

        public void stop() {
            def client = executable()
            docker.script.withEnv(["JD_ID=${id}"]) {
                docker.shell(isUnix, client + ' stop "' + docker.asEnv(isUnix,'JD_ID') + '" && ' + client + ' rm -f --volumes "' + docker.asEnv(isUnix, 'JD_ID') + '"')
            }
        }

        public void logs(String args = '') {
            def client = executable()
            docker.script.withEnv(["JD_ID=${id}"]) {
                docker.shell(isUnix, client + ' logs' + (args != '' ? ' ' + args : '') + ' "' + docker.asEnv(isUnix, 'JD_ID') + '"')
            }
        }

        public String port(int port) {
            def client = executable()
            docker.script.withEnv(["JD_ID=${id}", "JD_PORT=${port}"]) {
                docker.shell(isUnix, [script: docker.noEcho(isUnix) + client + ' port "' + docker.asEnv(isUnix, 'JD_ID') + '" "' + docker.asEnv(isUnix, 'JD_PORT') + '"', returnStdout: true]).trim()
            }
        }

        public String exec(String command) {
            def client = executable()
            docker.script.withEnv(["JD_ID=${id}", "JD_COMMAND=${command}"]) {
                // The command runs through the container's own shell, so it is never parsed by the agent's shell.
                def shell = isUnix ? 'sh -c' : 'cmd /c'
                docker.shell(isUnix, [script: docker.noEcho(isUnix) + client + ' exec "' + docker.asEnv(isUnix, 'JD_ID') + '" ' + shell + ' "' + docker.asEnv(isUnix, 'JD_COMMAND') + '"', returnStdout: true]).trim()
            }
        }

        public String inspect(String format = '') {
            def client = executable()
            docker.script.withEnv(["JD_ID=${id}", "JD_FORMAT=${format}"]) {
                def formatArg = format != '' ? ' --format "' + docker.asEnv(isUnix, 'JD_FORMAT') + '"' : ''
                docker.shell(isUnix, [script: docker.noEcho(isUnix) + client + ' inspect' + formatArg + ' "' + docker.asEnv(isUnix, 'JD_ID') + '"', returnStdout: true]).trim()
            }
        }
    }

}
