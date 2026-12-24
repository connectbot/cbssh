---- MODULE ScheduleHistory ----
EXTENDS Naturals, Sequences, FiniteSets, TLC
Members(s) == {s[i] : i \in DOMAIN s}
Prefix(s,i) == SubSeq(s,1,i)
Has(s,a) == a \in Members(s)
Last(s) == s[Len(s)]
Prior(s) == Prefix(s,Len(s)-1)
First(s,a) == IF Has(s,a) THEN CHOOSE i \in DOMAIN s : s[i] = a /\ ~Has(Prefix(s,i-1),a)
              ELSE Len(s)+1
Earlier(s,a,b) == First(s,a) < First(s,b)
Only(cond,event) == IF cond THEN <<event>> ELSE <<>>
Result(s,state,effects) == <<Last(s),TRUE,state,effects>>

====
