# Authorized topic discovery

GET /v1/topics returns the authenticated credential's exact configured read/write grants, sorted by topic name. The response is {"topics":[{"topic":"family","read":true,"write":false}]}. It does not list other users' topics, message counts, credential digests, or activity. Invalid credentials receive 401; query parameters are rejected. This does not create topics, modify ACLs, or prove that a granted topic contains events. Future account and identity management remains independent of this endpoint.
