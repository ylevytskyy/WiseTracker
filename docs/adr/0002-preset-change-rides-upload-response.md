# 0002: Preset changes ride on the upload response

Status: accepted by the owner, 2026-12-10.

A parent's preset change is queued on the server and sent as a `setConfig` command in the response to the child's next upload, using the engine's existing server-to-device RPC; the parent sees Pending, Delivered and Applied. We chose this over push (a free personal Apple team cannot use APNs) and over a second live channel from the child, accepting that a child standing still picks up the change only when it next uploads. The command rides on every successful upload response until the change is Applied, since a lost response would otherwise strand it and `setConfig` is idempotent.

Amended 2026-12-10: the engine may already have the next upload in flight when the delivering response arrives; that upload still carries the old `X-Preset`, so Applied comes with the first upload started after delivery (measured: the second or third upload counted from the queue).
