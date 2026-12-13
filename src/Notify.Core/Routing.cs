using System.Text.RegularExpressions;
using Notifo.Domain;

namespace GoreeCloud.Notify;

/// <summary>Canonical topic identifiers. A match is not an authorization grant.</summary>
public static partial class Routing
{
    [GeneratedRegex(@"\A[a-z0-9][a-z0-9_-]{0,63}(?:/[a-z0-9][a-z0-9_-]{0,63}){0,7}\z", RegexOptions.CultureInvariant | RegexOptions.NonBacktracking)]
    private static partial Regex CanonicalTopic();

    public static bool IsValid(string? topic) =>
        topic is { Length: > 0 and <= 255 } && CanonicalTopic().IsMatch(topic) && TopicId.IsValid(topic);

    public static bool Matches(string? subscription, string? topic, bool descendants)
    {
        if (!IsValid(subscription) || !IsValid(topic)) return false;
        var key = new TopicId(subscription!);
        var candidate = new TopicId(topic!);
        var prefix = key.GetParts();
        var parts = candidate.GetParts();
        if (parts.Length < prefix.Length || (!descendants && parts.Length != prefix.Length)) return false;
        for (var i = 0; i < prefix.Length; i++)
            if (!string.Equals(prefix[i], parts[i], StringComparison.Ordinal)) return false;
        return true;
    }
}

public enum DeliveryPreference { Inherit, Send, Mute, Deny }
public enum DeliveryCondition { Inherit, Always, IfNotSeen, IfNotAcknowledged }
public enum Decision { Denied, Muted, Held, Eligible }
public sealed record Policy(DeliveryPreference Preference, DeliveryCondition Condition = DeliveryCondition.Inherit, int? DelaySeconds = null);
public sealed record Evaluation(Decision Decision, int DelaySeconds);

/// <summary>Pure planning only: no provider, queue, authorization, or delivery side effects.</summary>
public static class DeliveryPolicy
{
    public static Evaluation Evaluate(bool authorized, bool consent, bool quietHours,
        bool? seen, bool? acknowledged, IReadOnlyList<Policy> layers)
    {
        if (!authorized || !consent || layers is null || layers.Count is < 1 or > 16)
            return new(Decision.Denied, 0);
        var merged = new ChannelSetting();
        foreach (var layer in layers)
        {
            if (layer is null || !Enum.IsDefined(layer.Preference) || !Enum.IsDefined(layer.Condition)
                || layer.DelaySeconds is < 0 or > 86400)
                return new(Decision.Denied, 0);
            merged.OverrideBy(new ChannelSetting
            {
                Send = layer.Preference switch
                {
                    DeliveryPreference.Inherit => ChannelSend.Inherit,
                    DeliveryPreference.Send => ChannelSend.Send,
                    DeliveryPreference.Mute => ChannelSend.NotSending,
                    _ => ChannelSend.NotAllowed
                },
                Condition = layer.Condition switch
                {
                    DeliveryCondition.Always => ChannelCondition.Always,
                    DeliveryCondition.IfNotSeen => ChannelCondition.IfNotSeen,
                    DeliveryCondition.IfNotAcknowledged => ChannelCondition.IfNotConfirmed,
                    _ => ChannelCondition.Inherit
                },
                DelayInSeconds = layer.DelaySeconds
            });
        }
        if (merged.Send == ChannelSend.NotAllowed || merged.Send == ChannelSend.Inherit)
            return new(Decision.Denied, 0);
        if (merged.Send == ChannelSend.NotSending) return new(Decision.Muted, 0);
        // Unknown evidence cannot satisfy a conditional policy. Quiet hours never override consent.
        var permitted = merged.Condition switch
        {
            ChannelCondition.Always => true,
            ChannelCondition.IfNotSeen => seen == false,
            ChannelCondition.IfNotConfirmed => acknowledged == false,
            _ => false
        };
        return new(quietHours || !permitted ? Decision.Held : Decision.Eligible, merged.DelayInSeconds ?? 0);
    }
}
