$ErrorActionPreference = 'Stop'
$child = Start-Process -FilePath $env:STAGE_CHILD_EXE -ArgumentList $env:STAGE_CHILD_ARGS `
    -WindowStyle Hidden -RedirectStandardOutput $env:STAGE_CHILD_OUT `
    -RedirectStandardError $env:STAGE_CHILD_ERR -PassThru
[IO.File]::WriteAllText($env:STAGE_CHILD_PID_FILE, [string]$child.Id)
$child.WaitForExit()
exit $child.ExitCode
