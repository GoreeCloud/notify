using GoreeCloud.Notify;

if (args is ["match", var subscription, var topic] || args is ["match", _, _, "--descendants"])
{
    if (!Routing.IsValid(args[1]) || !Routing.IsValid(args[2]))
    {
        Console.Error.WriteLine("Invalid canonical topic.");
        return 2;
    }
    var match = Routing.Matches(args[1], args[2], args.Length == 4);
    Console.WriteLine(match ? "match" : "no-match");
    return match ? 0 : 1;
}
Console.Error.WriteLine("Usage: notify match SUBSCRIPTION TOPIC [--descendants] (offline preview)");
return 2;
