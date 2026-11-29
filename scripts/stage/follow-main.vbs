Option Explicit
Dim shell, args, quote, command
Set shell = CreateObject("WScript.Shell")
Set args = WScript.Arguments
If args.Count <> 3 Then WScript.Quit 2
quote = Chr(34)
command = quote & args(0) & quote & " -NoProfile -NonInteractive -ExecutionPolicy Bypass -File " _
    & quote & args(1) & quote & " -Repository " & quote & args(2) & quote
WScript.Quit shell.Run(command, 0, True)
