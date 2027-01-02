# Small security items: what was fixed and what was decided (saiku#2802)

| Item | Outcome |
|---|---|
| a. Mail to the operator ("email me this") | Fixed. The mail names the user who sent it, links become text, and an attachment that is not a PDF is refused (400). Mail that an admin sends keeps its links. |
| b. Database of the eval results | Fixed. It no longer opens a port. |
| c. Snapshot references | Fixed for `;`, which could add a filter. A `=` in a member stays allowed: only the first one in a filter separates, so it cannot change anything, and real member names have it. |
| d. `sql-serve` | Fixed for web pages: a request with an `Origin`, or without credentials under another `Host` than this machine, gets 403. **Decision:** on the loopback address it still starts without a password. Other programs of other users on the same machine can then query it; use `--auth-user` where that matters. |
| e. Recipient in the log | Fixed. Addresses are removed from the text of a mail failure. |
| f. Webhook addresses | Fixed: the named ranges are blocked. **Decision:** the HTTP client of the JDK resolves the name once more after our check, and it has no way to pin the address without breaking TLS host names. The check right before the request stays; a deployment that needs more should limit outgoing traffic. |
| g. Share and embed tokens on disk | Fixed. Files are named by, and hold, the SHA-256 of the token. Files of earlier versions are converted at the first start. The lists in the API return that id, which revokes a link but does not open it. |
| h. Credentials of export destinations | Fixed. They are encrypted with the key of the installation; earlier values are converted at the first start. |
| i. Left over from the demo | Fixed. The public grant of the demo query is withdrawn once when Saiku starts without demo mode. The unused passwords `admin` and `smith` in the H2 user table are replaced with random ones. |
| j. Smaller | Fixed: control characters in the subject of a digest; job files whose name is not the id of the job; the passwords in `saiku-beans.properties` (nothing used them). The session cookie already follows the forwarded scheme, and there is a test for it now. |

**Downgrade:** an earlier version cannot read the converted token files and export credentials. Keep a copy
of `share-tokens/`, `embed-tokens/` and `export-destinations/secrets.json` if you may go back.
