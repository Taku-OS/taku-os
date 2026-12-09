# Connector logos

`logos.json` holds one SVG per connector app, keyed by the app id in the broker's catalog
(`system/assistant/broker/org/agentos/lab/Connectors.java`). The artwork is each service's own
logo as served by Composio's logo service (`https://logos.composio.dev/api/<toolkit>`), with the
XML prolog, comments and editor metadata removed and every `id` prefixed with the app id, so several
logos on one page never share a mask, gradient or filter id. To add an app, fetch its logo there and add it under the new id;
`model.test.mjs` fails when an app has no logo or description.
