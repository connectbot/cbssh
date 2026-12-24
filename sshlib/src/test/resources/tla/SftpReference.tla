---- MODULE SftpReference ----
EXTENDS Naturals
\* SFTP v3. Each label is <<event, request ID, handle ID, effect>>.
\* Zero denotes an absent ID. A pending open reserves a slot, not a usable handle.
FileCommands(f) ==
    CASE f = "Unallocated" -> {<<"OpenFile","SEND_OPEN_FILE">>, <<"OpenDir","SEND_OPEN_DIR">>}
      [] f = "OpenFile" -> {<<"ReadFile","SEND_READ">>, <<"WriteFile","SEND_WRITE">>,
                            <<"CloseHandle","SEND_CLOSE_HANDLE">>}
      [] f = "OpenDir" -> {<<"ReadDir","SEND_READDIR">>, <<"CloseHandle","SEND_CLOSE_HANDLE">>}
      [] OTHER -> {}

Responses(p, h) ==
    {<<"ReceiveStatus",0,"DELIVER_STATUS">>} \cup
    CASE p = "PendingOpen" -> {<<"ReceiveHandle",h,"DELIVER_HANDLE">>}
      [] p = "PendingRead" -> {<<"ReceiveData",0,"DELIVER_DATA">>}
      [] p = "PendingName" -> {<<"ReceiveName",0,"DELIVER_NAME">>}
      [] p = "PendingRequest" -> {<<"ReceiveAttrs",0,"DELIVER_ATTRS">>}
      [] OTHER -> {}

SftpMoves(phase, files, pending, target) ==
    (IF phase = "CLOSED" THEN {} ELSE {<<"Disconnect",0,0,"DISCONNECT_SFTP">>}) \cup
    CASE phase = "UNINITIALIZED" -> {<<"SendInit",0,0,"SEND_INIT">>}
      [] phase = "WAIT_VERSION" -> {<<"ReceiveVersion",0,0,"RECEIVE_VERSION">>}
      [] phase = "READY" ->
          UNION {IF pending[r] = "None"
                 THEN {<<cmd,r,0,"SEND_REQUEST">> : cmd \in {"Request","RequestName","RequestStatus"}} \cup
                      UNION {{<<c[1],r,h,c[2]>> : c \in FileCommands(files[h])} : h \in DOMAIN files}
                 ELSE {<<a[1],r,a[2],a[3]>> : a \in Responses(pending[r],target[r])}
                 : r \in DOMAIN pending}
      [] OTHER -> {}

PendingAfter(op) ==
    CASE op \in {"OpenFile","OpenDir"} -> "PendingOpen"
      [] op = "ReadFile" -> "PendingRead"
      [] op = "ReadDir" -> "PendingName"
      [] op = "WriteFile" -> "PendingWrite"
      [] op = "CloseHandle" -> "PendingClose"
      [] op = "Request" -> "PendingRequest"
      [] op = "RequestName" -> "PendingName"
      [] op = "RequestStatus" -> "PendingStatus"
      [] OTHER -> "None"

FilesAfter(files, target, op, r, h) ==
    CASE op = "OpenFile" -> [files EXCEPT ![h] = "PendingFile"]
      [] op = "OpenDir" -> [files EXCEPT ![h] = "PendingDir"]
      [] op = "ReceiveHandle" -> [files EXCEPT ![h] = IF @ = "PendingFile" THEN "OpenFile" ELSE "OpenDir"]
      [] op = "CloseHandle" -> [files EXCEPT ![h] = "Closed"]
      [] op = "ReceiveStatus" /\ target[r] # 0 -> [files EXCEPT ![target[r]] = "Unallocated"]
      [] op = "Disconnect" -> [i \in DOMAIN files |-> IF files[i] = "Unallocated" THEN "Unallocated" ELSE "Closed"]
      [] OTHER -> files

SftpAfter(phase, files, pending, target, op, r, h) ==
    <<CASE op = "SendInit" -> "WAIT_VERSION"
        [] op = "ReceiveVersion" -> "READY"
        [] op = "Disconnect" -> "CLOSED"
        [] OTHER -> phase,
      FilesAfter(files,target,op,r,h),
      [i \in DOMAIN pending |-> IF op = "Disconnect" THEN "None"
                                ELSE IF i = r THEN PendingAfter(op) ELSE pending[i]],
      [i \in DOMAIN target |-> IF op = "Disconnect" THEN 0 ELSE IF i # r THEN target[i]
                               ELSE IF op \in {"OpenFile","OpenDir"} THEN h ELSE 0]>>

SftpSource(op) ==
    CASE op = "Disconnect" -> "CONNECTION_CONTROL"
      [] op \in {"ReceiveVersion","ReceiveHandle","ReceiveStatus","ReceiveData","ReceiveName","ReceiveAttrs"}
            -> "PARSED_PACKET"
      [] OTHER -> "LOCAL_COMMAND"
====
