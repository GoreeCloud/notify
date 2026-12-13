using GoreeCloud.Notify;
using Notifo.Domain;

int count = 0;
void Check(bool result, string label)
{
    if (!result) throw new Exception("FAILED: " + label);
    count++;
    Console.WriteLine("PASS " + label);
}
// Upstream TopicIdTests cases reproduced as a zero-package executable.
foreach (var t in new[]{"topic", "part1/part2", "part1 plus/part2", "part-one/part-two"})
    Check(TopicId.IsValid(t), "upstream valid " + t);
foreach (var t in new[]{"part-one//part-two", "part\none/part-two", "part$/part-two"})
    Check(!TopicId.IsValid(t), "upstream invalid " + t.Replace("\n", "<LF>"));
foreach (var t in new string?[]{null,"","a//b","/a","a/","a\n","a\r","a\u0000","A","a b","a/../b","a/$","a/%2f","a/é",new string('a',65),"a/b/c/d/e/f/g/h/i"})
    Check(!Routing.IsValid(t), "canonical rejects " + (t?.Length ?? -1));
Check(Routing.IsValid("wardveil/alerts-2"), "canonical accepts");
Check(Routing.Matches("a","a",false),"exact");
Check(Routing.Matches("a","a/b",true),"descendant");
Check(!Routing.Matches("a","ab",true),"prefix boundary");
Check(!Routing.Matches("a","a/b",false),"exact only");
Check(!Routing.Matches("a/b","a",true),"reverse denied");
Check(!Routing.Matches("a","a/b\n",true),"invalid topic denied");
var allow = new Policy(DeliveryPreference.Send, DeliveryCondition.Always, 30);
Evaluation Eval(Policy[] layers, bool auth=true, bool consent=true, bool quiet=false, bool? seen=false, bool? ack=false)
    => DeliveryPolicy.Evaluate(auth,consent,quiet,seen,ack,layers);
Check(Eval([allow]) == new Evaluation(Decision.Eligible,30),"explicit eligible");
Check(Eval([allow],auth:false).Decision == Decision.Denied,"auth denied");
Check(Eval([allow],consent:false).Decision == Decision.Denied,"consent denied");
Check(Eval([allow],quiet:true).Decision == Decision.Held,"quiet hours");
Check(Eval([new(DeliveryPreference.Deny),allow]).Decision == Decision.Denied,"sticky deny");
Check(Eval([allow,new(DeliveryPreference.Deny)]).Decision == Decision.Denied,"later deny");
Check(Eval([allow,new(DeliveryPreference.Mute)]).Decision == Decision.Muted,"mute");
Check(Eval([allow,new(DeliveryPreference.Inherit,DelaySeconds:12)]).DelaySeconds == 12,"delay override");
Check(Eval([new(DeliveryPreference.Inherit)]).Decision == Decision.Denied,"default deny");
Check(Eval([new(DeliveryPreference.Send)]).Decision == Decision.Held,"condition unresolved");
Check(Eval([new(DeliveryPreference.Send,DeliveryCondition.IfNotSeen)],seen:null).Decision == Decision.Held,"unknown seen");
Check(Eval([new(DeliveryPreference.Send,DeliveryCondition.IfNotSeen)],seen:true).Decision == Decision.Held,"already seen");
Check(Eval([new(DeliveryPreference.Send,DeliveryCondition.IfNotSeen)]).Decision == Decision.Eligible,"not seen");
Check(Eval([new(DeliveryPreference.Send,DeliveryCondition.IfNotAcknowledged)],ack:null).Decision == Decision.Held,"unknown ack");
Check(Eval([new(DeliveryPreference.Send,DeliveryCondition.IfNotAcknowledged)],ack:true).Decision == Decision.Held,"acknowledged");
Check(Eval([new(DeliveryPreference.Send,DeliveryCondition.IfNotAcknowledged)]).Decision == Decision.Eligible,"not acknowledged");
Check(Eval([new((DeliveryPreference)99)]).Decision == Decision.Denied,"invalid enum");
Check(Eval([new(DeliveryPreference.Send,(DeliveryCondition)99)]).Decision == Decision.Denied,"invalid condition");
Check(Eval([allow,new(DeliveryPreference.Inherit,DelaySeconds:-1)]).Decision == Decision.Denied,"negative delay");
Check(Eval([allow,new(DeliveryPreference.Inherit,DelaySeconds:86401)]).Decision == Decision.Denied,"excessive delay");
Check(Eval([]).Decision == Decision.Denied,"empty policy");
Check(Eval(Enumerable.Repeat(allow,17).ToArray()).Decision == Decision.Denied,"too many layers");
Console.WriteLine($"{count} checks passed");
