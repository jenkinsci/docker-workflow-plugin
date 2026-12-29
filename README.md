# Docker Pipeline (docker-workflow plugin)

[![Jenkins Plugin](https://img.shields.io/jenkins/plugin/v/docker-workflow.svg)](https://plugins.jenkins.io/docker-workflow)
[![Jenkins Plugin Installs](https://img.shields.io/jenkins/plugin/i/docker-workflow.svg?color=blue)](https://plugins.jenkins.io/docker-workflow)
[![Jenkins](https://img.shields.io/badge/Jenkins-2.541.3%2B-blue?logo=jenkins&logoColor=white)](https://plugins.jenkins.io/docker-workflow)
[![Release date](https://img.shields.io/github/release-date/jenkinsci/docker-workflow-plugin.svg)](https://github.com/jenkinsci/docker-workflow-plugin/releases/latest)

[![Build Status](https://ci.jenkins.io/buildStatus/icon?job=Plugins/docker-workflow-plugin/master)](https://ci.jenkins.io/job/Plugins/job/docker-workflow-plugin/job/master/)
[![cd](https://github.com/jenkinsci/docker-workflow-plugin/actions/workflows/cd.yaml/badge.svg)](https://github.com/jenkinsci/docker-workflow-plugin/actions/workflows/cd.yaml)
[![Jenkins Security Scan](https://github.com/jenkinsci/docker-workflow-plugin/actions/workflows/jenkins-security-scan.yml/badge.svg)](https://github.com/jenkinsci/docker-workflow-plugin/actions/workflows/jenkins-security-scan.yml)

[![Open issues](https://img.shields.io/github/issues/jenkinsci/docker-workflow-plugin.svg)](https://github.com/jenkinsci/docker-workflow-plugin/issues)

Build, test and use Docker images from Jenkins Pipeline.

The plugin adds a `docker` global variable to Pipeline scripts and the `docker` / `dockerfile` agents to Declarative Pipeline. With it you can:

- run build steps inside a container (`inside`, or `agent { docker ... }`)
- build images from a `Dockerfile` and push them to a registry
- run sidecar containers for tests (`withRun`, `run`)
- log in to private registries and talk to remote Docker daemons using Jenkins credentials (`withRegistry`, `withServer`)

## Installation and downloads

The plugin is used by close to 90,000 Jenkins installations (see the installs badge above for the live count).

- Install it from **Manage Jenkins > Plugins** by searching for "Docker Pipeline".
- With the plugin installation manager: `jenkins-plugin-cli --plugins docker-workflow`
- Download the latest `.hpi` directly: [docker-workflow.hpi](https://updates.jenkins.io/latest/docker-workflow.hpi)
- All released versions: [update center archive](https://updates.jenkins.io/download/plugins/docker-workflow/)

## Quick start

Run steps inside a container in Declarative Pipeline:

```groovy
pipeline {
    agent {
        docker { image 'maven:3-eclipse-temurin-21' }
    }
    stages {
        stage('Build') {
            steps {
                sh 'mvn -B verify'
            }
        }
    }
}
```

Or in Scripted Pipeline, build an image, test it and push it:

```groovy
node('docker') {
    checkout scm
    def app = docker.build("my-org/my-app:${env.BUILD_NUMBER}")
    app.inside {
        sh './run-tests.sh'
    }
    docker.withRegistry('https://registry.example.com', 'registry-credentials-id') {
        app.push()
        app.push('latest')
    }
}
```

## Image and Container methods

`docker.image(name)` and `docker.build(name)` return an `Image`. To start a container from that image, choose one of these methods.

| Call | What it does | Cleanup |
| --- | --- | --- |
| `image.inside { ... }` | Runs shell steps in the container with the agent workspace mounted. | Jenkins stops the container when the block ends. |
| `image.withRun { c -> ... }` | Starts a sidecar for the block and passes its `Container` handle as `c`. | Jenkins calls `c.stop()` in a `finally` block. |
| `def c = image.run()` | Starts a container in the background and returns its `Container` handle. | Call `c.stop()` in your own `finally` block. |

With `run` and `withRun`, shell steps stay on the agent by default. For example, in a `withRun` block on a Linux agent, `sh 'hostname'` prints the agent's hostname. `c.exec('hostname')` runs the command in the sidecar and returns its output as a string.

Use `c.logs()` to print container logs to the build log, `c.port(8080)` to look up the host mapping for a published port, and `c.inspect()` to get the container's Docker metadata. `c.stop()` stops and removes the container.

For all methods and arguments, open _Pipeline Syntax_ > _Global Variable Reference_ in a Pipeline job or read the [`docker` help source](src/main/resources/org/jenkinsci/plugins/docker/workflow/DockerDSL/help.jelly). The [full guide](docs/docker-workflow.md) covers image requirements for `inside`, Windows containers and how interrupted steps are stopped.

## Requirements

- Jenkins 2.541.3 or newer.
- A Docker CLI on the agent that runs the steps, talking to a Docker daemon (local or remote via `DOCKER_HOST` / `withServer`). Podman with its Docker-compatible CLI is detected too.
- `inside` and the Declarative `docker` agent work on Linux agents and on Windows agents with Windows containers.
- On Linux, `inside` keeps the container running with `cat`. For an image without `cat`, set the `DEFAULT_DOCKER_COMMAND` environment variable on the agent to another command that waits forever, e.g. `sleep infinity`.

## System properties

These can be set on the controller with `-D<name>=<value>`.

| Property | Default | What it does |
| --- | --- | --- |
| `org.jenkinsci.plugins.docker.workflow.client.DockerClient.CLIENT_TIMEOUT` | `180` | Seconds to wait for short Docker CLI calls such as `inspect`, `stop` and `rm`. |
| `org.jenkinsci.plugins.docker.workflow.client.DockerClient.SKIP_RM_ON_STOP` | `false` | Leave containers in place after they're stopped instead of removing them. |
| `org.jenkinsci.plugins.docker.workflow.WithContainerStep.DISABLE_VOLUMES_FROM` | `false` | When the agent itself runs in a container, mount only the workspace into `inside` containers instead of using `--volumes-from`. |
| `org.jenkinsci.plugins.docker.workflow.WithContainerStep.EXEC_AS_AGENT_USER` | `false` | Start `inside` containers as the image's own user instead of with `-u`, and run each step as the agent user through `docker exec --user`. Useful when the entrypoint needs root to set things up. Linux containers only. |
| `org.jenkinsci.plugins.docker.workflow.WithContainerStep.WINDOWS_KILL_PROCESSES` | `true` | Stop the processes of an interrupted step in Windows containers. |
| `org.jenkinsci.plugins.docker.workflow.WithContainerStep.WINDOWS_KILL_TIMEOUT` | `10` | Seconds to wait for each `docker` command used to stop those processes. |
| `org.jenkinsci.plugins.docker.workflow.WithContainerStep.WINDOWS_MOUNT_WORKSPACE_DRIVE` | `false` | On Windows, when the workspace isn't on `C:`, mount its whole drive into `inside` containers, since Docker can't mount the directory alone. This exposes the rest of that drive to the container. |

## Reporting issues

Please open a [GitHub issue](https://github.com/jenkinsci/docker-workflow-plugin/issues) with your Jenkins, plugin and Docker versions, a minimal Jenkinsfile and the build log. Older reports from the Jenkins Jira were imported into GitHub issues. Security issues should be reported as described in the [Jenkins security policy](https://www.jenkins.io/security/reporting/).

## Contributing

Pull requests are welcome. Please link the issue your change fixes and include a test where you can. Most tests need a local Docker daemon, and the Windows tests need a Windows host with Docker, so it's fine to rely on CI for those. The general [Jenkins plugin contribution guide](https://www.jenkins.io/participate/code/) applies as well.

## Maintainers

- Srinivas Chippagiri ([@cvas22](https://github.com/cvas22))

### Emeritus maintainers

Thanks to everyone who maintained this plugin before:

- Jesse Glick ([@jglick](https://github.com/jglick))
- Oleg Nenashev ([@oleg-nenashev](https://github.com/oleg-nenashev))
- Andrew Bayer ([@abayer](https://github.com/abayer))
- Devin Nusbaum ([@dwnusbaum](https://github.com/dwnusbaum))
- Carroll Chiou ([@car-roll](https://github.com/car-roll))
- Robert Sandell ([@rsandell](https://github.com/rsandell))
- Jérôme Pochat ([@jeromepochat](https://github.com/jeromepochat))

## License

[MIT License](LICENSE.txt)
