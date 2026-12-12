[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Notification webhook

DroidPod can push each new notification to an HTTP endpoint of yours the moment it arrives, so an agent or
automation does not have to poll `phone_notifications`. Set it up under **Settings → Notification webhook**:

- **Webhook URL.** `https://…` or `http://…`. Leave it empty to turn the webhook off.
- **Signing secret** (optional). When set, every delivery is signed with it.
- **Apps** (optional). A comma-separated list of package names, such as `com.whatsapp, com.kakao.talk`;
  an entry ending in `.*` covers everything below it. Blank means every app that Sensitive App Guard allows.
- **Save** stores the three fields. **Send Test** saves them too, sends a `test` event and shows the
  receiver's answer in the status line (`Last test: 200 OK`, or the error).

**Public and tailnet URLs both work.** Deliveries are sent by DroidPod's embedded server, which is itself a
node of your tailnet. A URL that points at another device of your tailnet
(`http://my-server.<your-tailnet>.ts.net:8080/hook`, a bare MagicDNS name, or a `100.64.0.0/10` /
`fd7a:115c:a1e0::/48` address) travels through the tailnet, without the Tailscale app being installed on
the phone. Any other URL is sent over the open internet.

## What a delivery looks like

```http
POST /hook HTTP/1.1
Content-Type: application/json
User-Agent: DroidPod/0.7.0
X-DroidPod-Event: notification
X-DroidPod-Signature: sha256=3f6c…  (only when a signing secret is set)

{"event":"notification","id":"0|com.example.chat|7|null|10123","package":"com.example.chat","app":"Example Chat","title":"Ada","text":"Lunch at noon?","timestamp":1800000123,"replyable":true,"reply_key":"0|com.example.chat|7|null|10123~1a2b3c4d"}
```

| Field | Meaning |
| --- | --- |
| `event` | `notification`, or `test` for the **Send Test** button |
| `id` | Android's key for the notification. An update of the same notification keeps its `id` |
| `package`, `app` | Package name and display name of the app that posted it |
| `title`, `text` | The notification's title and (expanded) text; `text` is cut off after 4,000 characters |
| `room` | Conversation or group title. Present only when the notification has one |
| `timestamp` | When it was posted, in Unix seconds |
| `replyable` | Whether it offers an inline reply |
| `reply_key` | Present when `replyable`. Pass it to `phone_reply_notification` to answer through MCP |

A test event is `{"event":"test","service":"droidpod","timestamp":1800000000}`.

## Verifying the signature

`X-DroidPod-Signature` is `sha256=` followed by the hex HMAC-SHA256 of the **raw request body**, keyed with
the signing secret. Compute it over the bytes you received, before parsing them, and compare in constant time:

```python
import hashlib, hmac

def is_from_droidpod(secret: str, raw_body: bytes, signature_header: str) -> bool:
    expected = "sha256=" + hmac.new(secret.encode(), raw_body, hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, signature_header or "")
```

Use a signing secret whenever the URL is reachable by anyone but you, and prefer `https://` for anything
outside your tailnet: the body is the content of your notifications.

## What is and is not sent

- **Nothing while paused.** The **Pause** switch stops notification webhooks along with everything else.
  Notifications that arrive during a pause are not sent later. (**Send Test** still works: it carries no
  phone content and only you can press it.)
- **Nothing from protected apps.** With Sensitive App Guard on, notifications from the guarded banking,
  wallet, 2FA and password-manager apps never leave the phone.
- **Nothing from DroidPod itself**, and nothing outside the **Apps** list when one is set.
- **No repeats.** A notification that is re-posted with the same content is sent once, and progress
  notifications (downloads, uploads) are skipped.
- **Never to the phone itself.** Only `http` and `https` URLs are accepted, and loopback and unspecified
  addresses (`localhost`, `127.0.0.0/8`, `::1`, `0.0.0.0`, `::`) are refused, both as written and after DNS
  resolution, so a webhook cannot be aimed at DroidPod's own internal ports. Redirects are not followed.
- **Best effort.** Each delivery gets 8 seconds and one attempt; anything but a `2xx` answer counts as
  failed and is shown in the status line. At most 64 deliveries wait in line, and a burst beyond that is
  dropped rather than delayed.

The webhook URL and the signing secret are settings of the phone's owner: a connected MCP client can neither
read nor change them, since DroidPod's own screen is off limits to remote input and both fields are masked
in its screen tree. Neither is written to the device log.
