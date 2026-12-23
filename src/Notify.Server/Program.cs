using GoreeCloud.Notify.Server;
using Microsoft.Extensions.Logging;

const int Failed = 1, Usage = 2;
if (args is not [("run" or "check" or "health") and var command, var path])
{
    Console.Error.WriteLine("""
        Usage: notify-server COMMAND SETTINGS_FILE
          run     Start Notify. SIGHUP applies changed grants, passwords and certificate. SIGTERM stops it.
          check   Try the settings, files, database logins and Identity. Changes nothing.
          health  Exit 0 if the running server is ready.
        """);
    return Usage;
}
using var logs = LoggerFactory.Create(NotifyServer.Logging);
var log = logs.CreateLogger("GoreeCloud.Notify.Server");
try
{
    if (command == "health") return await NotifyServer.HealthyAsync(path) ? 0 : Failed;
    await (command == "check" ? NotifyServer.CheckAsync(path, log) : NotifyServer.RunAsync(path, log));
    return 0;
}
catch (Exception e)
{
    log.LogCritical("Notify cannot {Command}: {Problem}", command == "check" ? "use these settings" : command, NotifyServer.Describe(e));
    return Failed;
}
