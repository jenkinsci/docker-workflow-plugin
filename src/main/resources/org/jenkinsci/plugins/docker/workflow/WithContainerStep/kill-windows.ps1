# Stops the processes of a durable task (sh/bat/powershell/pwsh step) running in a Windows container.
#
# WithContainerStep's launcher decorator runs this script inside the container (docker exec) when
# Launcher.kill({JENKINS_SERVER_COOKIE: <cookie>}) is called, typically because the step was interrupted.
# It is the Windows counterpart of the `ps e` / `kill` code used for Linux containers.
#
# On Linux, the processes of a step are found by the cookie in their environment. Windows has no tool
# that can read the environment of another process, so the cookie is recomputed instead: durable-task
# derives it from the step's working directory ("durable-" + hex(SHA-256 or MD5 of the path)), and every
# process of the step has its control directory, <working directory><separator>tmp\durable-<id>, on its
# command line. Processes whose command line contains such a directory for a working directory with a
# matching cookie belong to the step.
#
# The outermost of those processes is durable-task's wrapper, which writes the exit code of the step to
# the result file when its children end. Like the Linux code (see the `jsc` variable in durable-task's
# BourneShellScript), this script leaves the wrapper running and kills everything below it, so the step
# ends normally as interrupted and the container stays usable for later steps (post, retry, catchError).
#
# Process information comes from WMI (Get-CimInstance) when available, otherwise (e.g. nanoserver with
# PowerShell 7, which has no WMI) from Get-Process plus NtQueryInformationProcess, declared at run time
# through Reflection.Emit so that no compiler is needed. Works with Windows PowerShell 5.1 and PowerShell 7.
#
# Every function only uses its parameters and local variables and returns its result; the main block at
# the end passes the results along and writes the output. Output is informational only and is logged by
# Jenkins at FINE level. Exit code 0 means the script ran, whether or not any process was found.
#
# Keep this file ASCII: Windows PowerShell 5.1 reads scripts without a byte order mark in the ANSI code page.

[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)] [string] $Cookie,
    [string] $Separator = '@'
)

Set-StrictMode -Version 3.0
$ErrorActionPreference = 'Stop'

# Lowercase hex digest of the UTF-8 bytes of $Text, or $null if the algorithm is not available
# (e.g. MD5 when FIPS mode is enforced).
function Get-Digest {
    param([string] $Algorithm, [string] $Text)
    try {
        if ($Algorithm -eq 'SHA256') {
            $hash = [Security.Cryptography.SHA256]::Create()
        } else {
            $hash = [Security.Cryptography.MD5]::Create()
        }
    } catch {
        return $null
    }
    try {
        return (($hash.ComputeHash([Text.Encoding]::UTF8.GetBytes($Text)) | ForEach-Object { $_.ToString('x2') }) -join '')
    } finally {
        $hash.Dispose()
    }
}

# True if $Cookie is durable-task's cookie for the working directory $Directory.
function Test-Cookie {
    param([string] $Directory, [string] $Cookie)
    foreach ($algorithm in 'SHA256', 'MD5') {
        $digest = Get-Digest -Algorithm $algorithm -Text $Directory
        if ($null -ne $digest -and $Cookie -eq "durable-$digest") {
            return $true
        }
    }
    return $false
}

# True if the command line refers to a control directory of a working directory whose cookie is $Cookie.
# The working directory is the text between a path start (drive letter or UNC prefix) and the marker;
# every possible start is tried, since the command line may contain other paths before it.
function Test-CommandLine {
    param([string] $CommandLine, [string] $Cookie, [string] $Separator)
    foreach ($marker in "${Separator}tmp\durable-", "${Separator}tmp/durable-") {
        $index = $CommandLine.IndexOf($marker, [StringComparison]::OrdinalIgnoreCase)
        while ($index -gt 0) {
            $head = $CommandLine.Substring(0, $index)
            foreach ($start in [regex]::Matches($head, '[A-Za-z]:[\\/]|\\\\')) {
                if (Test-Cookie -Directory $head.Substring($start.Index) -Cookie $Cookie) {
                    return $true
                }
            }
            $index = $CommandLine.IndexOf($marker, $index + 1, [StringComparison]::OrdinalIgnoreCase)
        }
    }
    return $false
}

# A type with the native functions used by Get-NativeInfo, declared with Reflection.Emit (no compiler needed).
function Initialize-Native {
    $name = New-Object Reflection.AssemblyName 'DockerWorkflowKill'
    $assembly = [Reflection.Emit.AssemblyBuilder]::DefineDynamicAssembly($name, [Reflection.Emit.AssemblyBuilderAccess]::Run)
    $module = $assembly.DefineDynamicModule('DockerWorkflowKill')
    $type = $module.DefineType('DockerWorkflowKill.Native', [Reflection.TypeAttributes]'Public, Class, Abstract, Sealed')
    $declarations = @(
        @('kernel32.dll', 'OpenProcess', [IntPtr], [Type[]] @([int], [bool], [int])),
        @('kernel32.dll', 'CloseHandle', [bool], [Type[]] @([IntPtr])),
        @('ntdll.dll', 'NtQueryInformationProcess', [int], [Type[]] @([IntPtr], [int], [IntPtr], [int], [int].MakeByRefType()))
    )
    foreach ($d in $declarations) {
        $method = $type.DefinePInvokeMethod($d[1], $d[0], [Reflection.MethodAttributes]'Public, Static, PinvokeImpl',
            [Reflection.CallingConventions]::Standard, $d[2], $d[3],
            [Runtime.InteropServices.CallingConvention]::Winapi, [Runtime.InteropServices.CharSet]::Unicode)
        $method.SetImplementationFlags([Reflection.MethodImplAttributes]::PreserveSig)
    }
    return $type.CreateType()
}

# Parent process ID and command line of a process, or $null if it cannot be opened.
# $Native is the type returned by Initialize-Native.
function Get-NativeInfo {
    param([Type] $Native, [int] $ProcessId)
    $handle = $Native::OpenProcess(0x1000, $false, $ProcessId) # PROCESS_QUERY_LIMITED_INFORMATION
    if ($handle -eq [IntPtr]::Zero) {
        return $null
    }
    $marshal = [Runtime.InteropServices.Marshal]
    try {
        $parentId = $null
        $size = 6 * [IntPtr]::Size # PROCESS_BASIC_INFORMATION
        $buffer = $marshal::AllocHGlobal($size)
        try {
            $length = 0
            if ($Native::NtQueryInformationProcess($handle, 0, $buffer, $size, [ref] $length) -eq 0) {
                $parentId = [int] $marshal::ReadIntPtr($buffer, 5 * [IntPtr]::Size).ToInt64() # InheritedFromUniqueProcessId
            }
        } finally {
            $marshal::FreeHGlobal($buffer)
        }
        $commandLine = $null
        $length = 0
        $null = $Native::NtQueryInformationProcess($handle, 60, [IntPtr]::Zero, 0, [ref] $length) # ProcessCommandLineInformation
        if ($length -gt 0) {
            $buffer = $marshal::AllocHGlobal($length)
            try {
                if ($Native::NtQueryInformationProcess($handle, 60, $buffer, $length, [ref] $length) -eq 0) {
                    # UNICODE_STRING { USHORT Length; USHORT MaximumLength; PWSTR Buffer; }
                    $chars = [int] (($marshal::ReadInt16($buffer) -band 0xFFFF) / 2)
                    $commandLine = $marshal::PtrToStringUni($marshal::ReadIntPtr($buffer, [IntPtr]::Size), $chars)
                }
            } finally {
                $marshal::FreeHGlobal($buffer)
            }
        }
        return [pscustomobject] @{ ParentId = $parentId; CommandLine = $commandLine }
    } finally {
        $null = $Native::CloseHandle($handle)
    }
}

# All processes in the container, with ID, parent ID, name, command line and start time.
# Returns Processes plus Source (CIM or native) and Warning (why WMI could not be used, or $null).
function Get-ProcessTable {
    $processes = New-Object Collections.Generic.List[object]
    try {
        foreach ($p in Get-CimInstance Win32_Process -Property ProcessId, ParentProcessId, Name, CommandLine, CreationDate) {
            $processes.Add([pscustomobject] @{
                Id = [int] $p.ProcessId
                ParentId = [int] $p.ParentProcessId
                Name = $p.Name
                CommandLine = $p.CommandLine
                Start = $p.CreationDate
            })
        }
        return [pscustomobject] @{ Source = 'CIM'; Warning = $null; Processes = $processes }
    } catch {
        $warning = "WMI not available ($($_.Exception.Message)), using Get-Process and NtQueryInformationProcess"
    }
    $processes.Clear()
    $native = Initialize-Native
    foreach ($p in Get-Process) {
        $info = Get-NativeInfo -Native $native -ProcessId $p.Id
        $start = $null
        try { $start = $p.StartTime } catch { }
        $processes.Add([pscustomobject] @{
            Id = $p.Id
            ParentId = $(if ($null -ne $info) { $info.ParentId } else { $null })
            Name = $p.ProcessName
            CommandLine = $(if ($null -ne $info) { $info.CommandLine } else { $null })
            Start = $start
        })
    }
    return [pscustomobject] @{ Source = 'native'; Warning = $warning; Processes = $processes }
}

# Splits the processes of the step(s) with $Cookie into Wrappers, the outermost matching processes whose
# parent still runs, which are kept, and Targets: their descendants, plus orphans of wrappers that are gone.
# $ExcludeId is a process never to match or kill (the one running this script).
function Find-StepProcesses {
    param([object[]] $Processes, [string] $Cookie, [string] $Separator, [int] $ExcludeId)
    $byId = @{}
    $children = @{}
    foreach ($p in $Processes) {
        $byId[$p.Id] = $p
        if ($null -ne $p.ParentId -and $p.ParentId -ne $p.Id) {
            if (-not $children.ContainsKey($p.ParentId)) {
                $children[$p.ParentId] = New-Object Collections.Generic.List[object]
            }
            $children[$p.ParentId].Add($p)
        }
    }

    $matched = @{}
    foreach ($p in $Processes) {
        if ($p.Id -ne $ExcludeId -and $p.CommandLine -and (Test-CommandLine -CommandLine $p.CommandLine -Cookie $Cookie -Separator $Separator)) {
            $matched[$p.Id] = $p
        }
    }

    $wrappers = New-Object Collections.Generic.List[object]
    $targets = New-Object Collections.Generic.List[object]
    $queue = New-Object Collections.Generic.Queue[object]
    foreach ($p in $matched.Values) {
        if ($null -ne $p.ParentId -and $matched.ContainsKey($p.ParentId)) {
            continue
        }
        $parent = $null
        if ($null -ne $p.ParentId -and $p.ParentId -ne 0 -and $byId.ContainsKey($p.ParentId)) {
            $parent = $byId[$p.ParentId]
            if ($null -ne $p.Start -and $null -ne $parent.Start -and $p.Start -lt $parent.Start) {
                $parent = $null # parent PID reused by a newer process
            }
        }
        if ($null -ne $parent) {
            $wrappers.Add($p)
        } else {
            $targets.Add($p)
        }
        $queue.Enqueue($p)
    }

    # Descendants. A child must not be older than its parent, so that a reused parent PID is not followed.
    $seen = @{}
    while ($queue.Count -gt 0) {
        $parent = $queue.Dequeue()
        if ($seen.ContainsKey($parent.Id)) {
            continue
        }
        $seen[$parent.Id] = $true
        if (-not $children.ContainsKey($parent.Id)) {
            continue
        }
        foreach ($child in $children[$parent.Id]) {
            if ($child.Id -eq $ExcludeId -or $seen.ContainsKey($child.Id)) {
                continue
            }
            if ($null -ne $child.Start -and $null -ne $parent.Start -and $child.Start -lt $parent.Start) {
                continue
            }
            $targets.Add($child)
            $queue.Enqueue($child)
        }
    }
    return [pscustomobject] @{ Matched = $matched.Count; Wrappers = $wrappers; Targets = $targets }
}

# Kills the processes. Returns one result per process, with Killed set if it was killed by this call.
function Stop-Processes {
    param([object[]] $Processes)
    foreach ($p in $Processes) {
        try {
            Stop-Process -Id $p.Id -Force
            [pscustomobject] @{ Killed = $true; Message = "killed $($p.Id) $($p.Name)" }
        } catch {
            if (Get-Process -Id $p.Id -ErrorAction SilentlyContinue) {
                [pscustomobject] @{ Killed = $false; Message = "could not kill $($p.Id) $($p.Name): $($_.Exception.Message)" }
            } else {
                [pscustomobject] @{ Killed = $false; Message = "already gone $($p.Id) $($p.Name)" }
            }
        }
    }
}

try {
    $stopwatch = [Diagnostics.Stopwatch]::StartNew()
    $table = Get-ProcessTable
    if ($null -ne $table.Warning) {
        Write-Output $table.Warning
    }
    $step = Find-StepProcesses -Processes $table.Processes -Cookie $Cookie -Separator $Separator -ExcludeId $PID
    foreach ($w in $step.Wrappers) {
        Write-Output "keeping wrapper $($w.Id) $($w.Name)"
    }
    $results = @(Stop-Processes -Processes $step.Targets)
    foreach ($r in $results) {
        Write-Output $r.Message
    }
    $killed = @($results | Where-Object { $_.Killed }).Count
    Write-Output "$($step.Matched) matching process(es), killed $killed of $($step.Targets.Count) in $($stopwatch.ElapsedMilliseconds) ms (process information from $($table.Source))"
    exit 0
} catch {
    Write-Output "failed: $($_.Exception.Message) at line $($_.InvocationInfo.ScriptLineNumber)"
    exit 2
}
