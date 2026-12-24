---- MODULE SftpClientStateMachineGenerated ----
\* Generated from SftpStateMachine. Do not edit.
\* Model SHA-256: f7715a62a4c42ef60695bca4fbb5f1f5039d87c8809d4e499f3c8ba8f149c75e
EXTENDS Naturals

CONSTANT MaxHandles, MaxRequests

HandleIDs == 1..MaxHandles
RequestIDs == 1..MaxRequests

VARIABLES state, previousState, event, origin, effects, previousHandles, activeHandle, activeRequest, handles, previousPendingRequests, pendingRequests, requestHandles

vars == <<state, previousState, event, origin, effects, previousHandles, activeHandle, activeRequest, handles, previousPendingRequests, pendingRequests, requestHandles>>

States == {"CLOSED", "READY", "UNINITIALIZED", "WAIT_VERSION"}
Events == {"CloseHandle", "Disconnect", "OpenDir", "OpenFile", "ReadDir", "ReadFile", "ReceiveAttrs", "ReceiveData", "ReceiveHandle", "ReceiveName", "ReceiveStatus", "ReceiveVersion", "Request", "RequestName", "RequestStatus", "SendInit", "WriteFile"}
Origins == {"CONNECTION_CONTROL", "LOCAL_COMMAND", "PARSED_PACKET"}
Effects == {"DELIVER_ATTRS", "DELIVER_DATA", "DELIVER_HANDLE", "DELIVER_NAME", "DELIVER_STATUS", "DISCONNECT_SFTP", "RECEIVE_VERSION", "SEND_CLOSE_HANDLE", "SEND_INIT", "SEND_OPEN_DIR", "SEND_OPEN_FILE", "SEND_READ", "SEND_READDIR", "SEND_REQUEST", "SEND_WRITE"}
HandleStates == {"Closed", "OpenDir", "OpenFile", "PendingDir", "PendingFile", "Unallocated"}

Init ==
    /\ state = "UNINITIALIZED"
    /\ previousState = "UNINITIALIZED"
    /\ event = "None"
    /\ origin = "LOCAL_COMMAND"
    /\ effects = {}
    /\ previousHandles = [h \in HandleIDs |-> "Unallocated"]
    /\ activeHandle = 0
    /\ activeRequest = 0
    /\ handles = [h \in HandleIDs |-> "Unallocated"]
    /\ previousPendingRequests = [r \in RequestIDs |-> "None"]
    /\ pendingRequests = [r \in RequestIDs |-> "None"]
    /\ requestHandles = [r \in RequestIDs |-> 0]

DISCONNECT_READY ==
    /\ state = "READY"
    /\ state' = "CLOSED"
    /\ previousState' = state
    /\ event' = "Disconnect"
    /\ origin' = "CONNECTION_CONTROL"
    /\ effects' = {"DISCONNECT_SFTP"}
    /\ previousHandles' = handles
    /\ activeHandle' = 0
    /\ activeRequest' = 0
    /\ handles' = [h \in HandleIDs |-> IF handles[h] = "Unallocated" THEN "Unallocated" ELSE "Closed"]
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [r \in RequestIDs |-> "None"]
    /\ requestHandles' = [r \in RequestIDs |-> 0]

DISCONNECT_UNINITIALIZED ==
    /\ state = "UNINITIALIZED"
    /\ state' = "CLOSED"
    /\ previousState' = state
    /\ event' = "Disconnect"
    /\ origin' = "CONNECTION_CONTROL"
    /\ effects' = {"DISCONNECT_SFTP"}
    /\ previousHandles' = handles
    /\ activeHandle' = 0
    /\ activeRequest' = 0
    /\ handles' = [h \in HandleIDs |-> IF handles[h] = "Unallocated" THEN "Unallocated" ELSE "Closed"]
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [r \in RequestIDs |-> "None"]
    /\ requestHandles' = [r \in RequestIDs |-> 0]

DISCONNECT_WAIT_VERSION ==
    /\ state = "WAIT_VERSION"
    /\ state' = "CLOSED"
    /\ previousState' = state
    /\ event' = "Disconnect"
    /\ origin' = "CONNECTION_CONTROL"
    /\ effects' = {"DISCONNECT_SFTP"}
    /\ previousHandles' = handles
    /\ activeHandle' = 0
    /\ activeRequest' = 0
    /\ handles' = [h \in HandleIDs |-> IF handles[h] = "Unallocated" THEN "Unallocated" ELSE "Closed"]
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [r \in RequestIDs |-> "None"]
    /\ requestHandles' = [r \in RequestIDs |-> 0]

RECEIVE_VERSION_WAIT_VERSION ==
    /\ state = "WAIT_VERSION"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "ReceiveVersion"
    /\ origin' = "PARSED_PACKET"
    /\ effects' = {"RECEIVE_VERSION"}
    /\ previousHandles' = handles
    /\ activeHandle' = 0
    /\ activeRequest' = 0
    /\ handles' = handles
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = pendingRequests
    /\ requestHandles' = requestHandles

SEND_INIT_UNINITIALIZED ==
    /\ state = "UNINITIALIZED"
    /\ state' = "WAIT_VERSION"
    /\ previousState' = state
    /\ event' = "SendInit"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_INIT"}
    /\ previousHandles' = handles
    /\ activeHandle' = 0
    /\ activeRequest' = 0
    /\ handles' = handles
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = pendingRequests
    /\ requestHandles' = requestHandles

AllocateHandle ==
    /\ state = "READY"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "OpenFile"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_OPEN_FILE"}
    /\ previousHandles' = handles
    /\ activeHandle' \in HandleIDs
    /\ activeRequest' \in RequestIDs
    /\ handles' = [handles EXCEPT ![activeHandle'] = "PendingFile"]
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "PendingOpen"]
    /\ requestHandles' = [requestHandles EXCEPT ![activeRequest'] = activeHandle']
    /\ handles[activeHandle'] = "Unallocated"
    /\ pendingRequests[activeRequest'] = "None"

AllocateDirHandle ==
    /\ state = "READY"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "OpenDir"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_OPEN_DIR"}
    /\ previousHandles' = handles
    /\ activeHandle' \in HandleIDs
    /\ activeRequest' \in RequestIDs
    /\ handles' = [handles EXCEPT ![activeHandle'] = "PendingDir"]
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "PendingOpen"]
    /\ requestHandles' = [requestHandles EXCEPT ![activeRequest'] = activeHandle']
    /\ handles[activeHandle'] = "Unallocated"
    /\ pendingRequests[activeRequest'] = "None"

ReadFileOp ==
    /\ state = "READY"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "ReadFile"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_READ"}
    /\ previousHandles' = handles
    /\ activeHandle' \in HandleIDs
    /\ activeRequest' \in RequestIDs
    /\ handles' = handles
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "PendingRead"]
    /\ requestHandles' = requestHandles
    /\ handles[activeHandle'] = "OpenFile"
    /\ pendingRequests[activeRequest'] = "None"

WriteFileOp ==
    /\ state = "READY"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "WriteFile"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_WRITE"}
    /\ previousHandles' = handles
    /\ activeHandle' \in HandleIDs
    /\ activeRequest' \in RequestIDs
    /\ handles' = handles
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "PendingWrite"]
    /\ requestHandles' = requestHandles
    /\ handles[activeHandle'] = "OpenFile"
    /\ pendingRequests[activeRequest'] = "None"

ReadDirOp ==
    /\ state = "READY"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "ReadDir"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_READDIR"}
    /\ previousHandles' = handles
    /\ activeHandle' \in HandleIDs
    /\ activeRequest' \in RequestIDs
    /\ handles' = handles
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "PendingName"]
    /\ requestHandles' = requestHandles
    /\ handles[activeHandle'] = "OpenDir"
    /\ pendingRequests[activeRequest'] = "None"

CloseHandleOp ==
    /\ state = "READY"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "CloseHandle"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_CLOSE_HANDLE"}
    /\ previousHandles' = handles
    /\ activeHandle' \in HandleIDs
    /\ activeRequest' \in RequestIDs
    /\ handles' = [handles EXCEPT ![activeHandle'] = "Closed"]
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "PendingClose"]
    /\ requestHandles' = requestHandles
    /\ handles[activeHandle'] \in {"OpenFile", "OpenDir"}
    /\ pendingRequests[activeRequest'] = "None"

RequestOp ==
    /\ state = "READY"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "Request"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_REQUEST"}
    /\ previousHandles' = handles
    /\ activeHandle' = 0
    /\ activeRequest' \in RequestIDs
    /\ handles' = handles
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "PendingRequest"]
    /\ requestHandles' = requestHandles
    /\ pendingRequests[activeRequest'] = "None"

RequestNameOp ==
    /\ state = "READY"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "RequestName"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_REQUEST"}
    /\ previousHandles' = handles
    /\ activeHandle' = 0
    /\ activeRequest' \in RequestIDs
    /\ handles' = handles
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "PendingName"]
    /\ requestHandles' = requestHandles
    /\ pendingRequests[activeRequest'] = "None"

RequestStatusOp ==
    /\ state = "READY"
    /\ state' = "READY"
    /\ previousState' = state
    /\ event' = "RequestStatus"
    /\ origin' = "LOCAL_COMMAND"
    /\ effects' = {"SEND_REQUEST"}
    /\ previousHandles' = handles
    /\ activeHandle' = 0
    /\ activeRequest' \in RequestIDs
    /\ handles' = handles
    /\ previousPendingRequests' = pendingRequests
    /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "PendingStatus"]
    /\ requestHandles' = requestHandles
    /\ pendingRequests[activeRequest'] = "None"

FulfillResponse ==
    \/ /\ state = "READY"
       /\ \E r \in RequestIDs :
           /\ pendingRequests[r] = "PendingOpen"
           /\ requestHandles[r] # 0
           /\ handles[requestHandles[r]] \in {"PendingFile", "PendingDir"}
           /\ state' = "READY"
           /\ previousState' = state
           /\ event' = "ReceiveHandle"
           /\ origin' = "PARSED_PACKET"
           /\ effects' = {"DELIVER_HANDLE"}
           /\ previousHandles' = handles
           /\ activeHandle' = requestHandles[r]
           /\ handles' = [handles EXCEPT ![requestHandles[r]] = IF handles[requestHandles[r]] = "PendingFile" THEN "OpenFile" ELSE "OpenDir"]
           /\ previousPendingRequests' = pendingRequests
           /\ activeRequest' = r
           /\ pendingRequests' = [pendingRequests EXCEPT ![r] = "None"]
           /\ requestHandles' = [requestHandles EXCEPT ![r] = 0]
    \/ /\ state = "READY"
       /\ state' = "READY"
       /\ previousState' = state
       /\ event' = "ReceiveData"
       /\ origin' = "PARSED_PACKET"
       /\ effects' = {"DELIVER_DATA"}
       /\ previousHandles' = handles
       /\ activeHandle' = 0
       /\ activeRequest' \in RequestIDs
       /\ handles' = handles
       /\ previousPendingRequests' = pendingRequests
       /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "None"]
       /\ requestHandles' = requestHandles
       /\ pendingRequests[activeRequest'] = "PendingRead"
    \/ /\ state = "READY"
       /\ state' = "READY"
       /\ previousState' = state
       /\ event' = "ReceiveName"
       /\ origin' = "PARSED_PACKET"
       /\ effects' = {"DELIVER_NAME"}
       /\ previousHandles' = handles
       /\ activeHandle' = 0
       /\ activeRequest' \in RequestIDs
       /\ handles' = handles
       /\ previousPendingRequests' = pendingRequests
       /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "None"]
       /\ requestHandles' = requestHandles
       /\ pendingRequests[activeRequest'] = "PendingName"
    \/ /\ state = "READY"
       /\ state' = "READY"
       /\ previousState' = state
       /\ event' = "ReceiveStatus"
       /\ origin' = "PARSED_PACKET"
       /\ effects' = {"DELIVER_STATUS"}
       /\ previousHandles' = handles
       /\ activeHandle' = 0
       /\ activeRequest' \in RequestIDs
       /\ handles' = IF requestHandles[activeRequest'] = 0 THEN handles ELSE [handles EXCEPT ![requestHandles[activeRequest']] = "Unallocated"]
       /\ previousPendingRequests' = pendingRequests
       /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "None"]
       /\ requestHandles' = [requestHandles EXCEPT ![activeRequest'] = 0]
       /\ pendingRequests[activeRequest'] # "None"
    \/ /\ state = "READY"
       /\ state' = "READY"
       /\ previousState' = state
       /\ event' = "ReceiveAttrs"
       /\ origin' = "PARSED_PACKET"
       /\ effects' = {"DELIVER_ATTRS"}
       /\ previousHandles' = handles
       /\ activeHandle' = 0
       /\ activeRequest' \in RequestIDs
       /\ handles' = handles
       /\ previousPendingRequests' = pendingRequests
       /\ pendingRequests' = [pendingRequests EXCEPT ![activeRequest'] = "None"]
       /\ requestHandles' = requestHandles
       /\ pendingRequests[activeRequest'] = "PendingRequest"

Next ==
    \/ DISCONNECT_READY
    \/ DISCONNECT_UNINITIALIZED
    \/ DISCONNECT_WAIT_VERSION
    \/ RECEIVE_VERSION_WAIT_VERSION
    \/ SEND_INIT_UNINITIALIZED
    \/ AllocateHandle
    \/ AllocateDirHandle
    \/ ReadFileOp
    \/ WriteFileOp
    \/ ReadDirOp
    \/ CloseHandleOp
    \/ RequestOp
    \/ RequestNameOp
    \/ RequestStatusOp
    \/ FulfillResponse

Spec == Init /\ [][Next]_vars
====
