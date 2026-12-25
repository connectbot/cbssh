---- MODULE CorrespondenceSchedules ----
EXTENDS WrapSchedules, PendingSchedules, ComposedSchedules, EpochSchedules, HandshakeSchedules, WireSchedules, TrustSchedules, ExtensionSchedules, AuthenticationSchedules, AgentSchedules, ForwardingSchedules, OwnerSchedules, ConnectionSchedules, ContinuationSchedules, FileSchedules, PipelineSchedules, WriterSchedules, ChannelSchedules, ScheduleHistory, Json
\* plan = <<family, fixed prefix, racing actions, happens-before pairs, fixed suffix>>.
\* Order is in the state, so merging TLC states cannot erase a schedule.
VARIABLES plan, order
Init == order = <<>>
Ready == {a \in Members(plan[3]) \ Members(order) :
              \A pair \in Members(plan[4]) : pair[2] = a => pair[1] \in Members(order)}
Next == UNCHANGED plan /\ \E a \in Ready : order' = Append(order,a)
Events == plan[2] \o order \o plan[5]
\* Observe SFTP requests at quiescence after each external action. The
\* response can be buffered before a receipt but must not satisfy a caller
\* without one. The earliest terminal event wins, independently for each ID.
DispatchResult(s,id) ==
    LET receipt == "Receipt" \o id
        packet == "Packet" \o id
        tick == "Timeout" \o id
        cancel == "Cancel" \o id
        failed == "Failure" \o id
        done(i) == LET h == Prefix(s,i) IN
            \/ Has(h,receipt) /\ Has(h,packet)
            \/ s[i] \in {tick,cancel,failed,"Stop"}
        terminals == {i \in DOMAIN s : done(i)}
    IN IF terminals = {} THEN "Waiting" ELSE
       LET a == s[CHOOSE i \in terminals : \A j \in terminals : i <= j]
       IN CASE a = cancel -> "Cancelled"
            [] a = tick -> "Timeout"
            [] a \in {"Stop",failed} -> "IoError"
            [] OTHER -> "Data" \o id
Dispatch(s) ==
    LET result(i) == DispatchResult(s,i)
        tracked(i) == result(i) = "Waiting" /\ ~Has(s,"Packet" \o i)
        ids == IF Head(s) = "IssueThree" THEN <<"1","2","3">> ELSE <<"1","2">>
    IN Result(s,[i \in DOMAIN ids |-> result(ids[i])] \o [i \in DOMAIN ids |-> tracked(ids[i])],
              IF Len(s) = 1 THEN [i \in DOMAIN ids |-> "queue" \o ids[i]] ELSE <<>>)

\* The frame writer has one suspended write and sixteen buffered frames.
\* Closing before the release fails the entire outstanding set. A cancelled
\* sender cannot retract already admitted work.
Queue(s) ==
    LET win == Earlier(s,"Release","Stop")
        stop == Earlier(s,"Stop","Release")
        cancel == Earlier(s,"Cancel","Release") /\ Earlier(s,"Cancel","Stop")
        outcome == IF win THEN "Done" ELSE IF stop THEN "Failed" ELSE "Waiting"
        sent == IF cancel THEN 17 ELSE 18
    IN Result(s,<<outcome,IF cancel \/ stop THEN "Cancelled" ELSE outcome,IF win THEN sent ELSE 1,stop>>,
        CASE Last(s) = "Fill" -> <<"write1">>
          [] Last(s) = "Release" /\ win -> [i \in 1..(sent-1) |-> "write" \o ToString(i+1)]
          [] OTHER -> <<>>)

Observation(f,s) ==
    CASE f = "Dispatcher" -> Dispatch(s)
      [] f = "FrameQueue" -> Queue(s)
      [] f \in {"SessionSend","ForwardSend"} -> SendStep(s)
      [] f = "Streams" -> StreamStep(s)
      [] f = "Writer" -> WriterStep(s)
      [] f = "Sustained" -> Replenish(s)
      [] f = "Pipeline" -> Pipeline(s)
      [] f = "File" -> FileStep(s)
      [] f = "Handles" -> HandleStep(s)
      [] f = "ChannelTasks" -> ChannelTasks(s)
      [] f = "SftpTasks" -> SftpTasks(s)
      [] f = "GlobalTasks" -> GlobalTasks(s)
      [] f = "OwnerTasks" -> OwnerTasks(s)
      [] f = "WriterTasks" -> WriterTasks(s)
      [] f = "Exec" -> Exec(s)
      [] f = "BufferedReplies" -> BufferedReplies(s)
      [] f = "Opening" -> Opening(s)
      [] f = "Sessions" -> Sessions(s)
      [] f = "Owner" -> OwnerStep(s)
      [] f = "Ownership" -> Ownership(s)
      [] f = "RemoteForward" -> RemoteHandlers(s)
      [] f = "Socks" -> SocksStep(s)
      [] f = "Binding" -> AgentBinding(s)
      [] f = "Agent" -> AgentWorker(s)
      [] f = "Authentication" -> Authentication(s)
      [] f = "Extensions" -> ExtensionStep(s)
      [] f = "Certificate" -> CertificateStep(s)
      [] f = "Trust" -> TrustStep(s)
      [] f = "Banner" -> Identification(s)
      [] f = "Length" -> FrameLength(s)
      [] f = "Protection" -> Protection(s)
      [] f = "Epochs" -> EpochStep(s)
      [] f = "Handshake" -> Handshake(s)
      [] f = "Subsystem" -> Subsystem(s)
      [] f = "Capacity" -> Capacity(s)
      [] f = "Pending" -> PendingStep(s)
      [] f = "Wrap" -> WrapStep(s)
Export == IF Len(order) = Len(plan[3])
          THEN PrintT(ToJson(<<"Schedule",plan[1],[i \in DOMAIN Events |-> Observation(plan[1],Prefix(Events,i))]>>))
          ELSE TRUE
====
