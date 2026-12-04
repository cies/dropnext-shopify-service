# Public app verification

What to check by hand before retailers install the public DropNext app, and the open questions only a real shop can
answer. The automated tests cover both services against fakes of Shopify; these checks cover what the fakes cannot:
Shopify's own answers, the Partner Dashboard's configuration and the browser round trip through the Shopify admin.
How the install works is in the monolith's `docs/shopify-install.md`, the privacy requests in its
`docs/shopify-privacy-requests.md`, and the DSS's half in `.claude/rules/oauth-install.md`.

## Where to run them

The public app runs only where `SHOPIFY_APP_CUSTOM` is not `true`: production (staging keeps the custom app).
Run the checks there, on a development store, before the listing's link goes to any retailer.
The listing has limited visibility, so nobody else finds the app meanwhile.

Follow each step in Logflare by its `trace_id`: the DSS forwards its own on every call to the monolith,
so one query shows both services' lines of a step.

## Before the first install

1. **The app's configuration is released.** `shopify.app.toml` holds the public app's `client_id`, and a human ran
   `shopify app deploy`. The Partner Dashboard shows `https://dss.dropnext.com/app` as the app URL,
   `https://dss.dropnext.com/oauth/callback` as the redirect URL, and the three compliance topics at
   `https://dss.dropnext.com/webhooks/shopify`.
2. **Protected customer data is granted.** The Level 2 fields the order import reads (the shipping name, address and
   phone, and the buyer's e-mail) are requested and approved in the Partner Dashboard. Without that, Shopify answers
   them as `null` (see check 12).
3. **Both services started.** The monolith logs `Ready to accept HTTP requests`, so it found
   `SHOPIFY_APP_LISTING_URL` and `SHOPIFY_SHOP_LINK_KEY`. The DSS's `/health` answers `200`.
   The two secrets hold the same `SHOPIFY_SHOP_LINK_KEY`: a link signed with another key fails check 6.

## The install

4. **"Add Shopify store"** on Settings › Stores explains the round trip and links to the listing.
   The link opens the listing.
5. **Install from the listing.** Shopify asks for the scopes, and the browser lands on the app in the shop's admin.
   Its page says the store is not connected to DropNext yet and shows "Finish in DropNext".
   The DSS API log has a `PUT /pending-installations` with status `200`.
6. **"Finish in DropNext", signed out.** It opens the retailer portal's sign-in in a new tab, and after the sign-in the
   confirmation "Add the Shopify store <shop>.myshopify.com to <retailer>?".
   Signed in as a user who may not manage stores, it goes to Settings › Stores with a message instead.
7. **Confirm, then save the form.** The form is prefilled with Shopify's name of the shop, its subdomain (read-only)
   and the main shipping region of its country. Saving creates the store and sends the browser to the app in the
   Shopify admin, which now says the store is connected. The catalog backfill brings in the shop's products.
8. **An expired link.** Keep a "Finish in DropNext" tab open for more than 15 minutes, then confirm: it is refused.
   Reloading the app in the Shopify admin gives a fresh link that works.
9. **Another retailer.** Open a link of an install that a retailer already claimed while signed in as a user of
   another retailer: it is refused with "linked to another DropNext account".
10. **Discard.** Install on a second development store, claim it, and choose "Discard" on Settings › Stores instead
    of finishing. The install is gone from the list. Opening the app in that shop's admin starts OAuth again.

## The tokens

11. **The refresh.** Right after the save, the store's access token expires in an hour and its refresh token in 90
    days. The job `RefreshExpiringShopifyTokens` refreshes a token once it has less than 25 minutes left, and it runs
    every five minutes, so within about 40 minutes of the install the access token's expiry moves an hour ahead.
    `shopify_stores.token_refresh_failed_at` stays empty, and the DSS API log has a `POST` to
    `/stores/shopify-token/refresh` answered `200`.

## Orders and buyer data

12. **An order.** Place an order on the development store after the store was added. It is imported with the
    buyer's shipping name, address and phone, and the e-mail. A `null` among them means check 2 is not done.
    An order placed before the store was added is not imported: webhooks of a shop that is no store yet are skipped.

## Uninstall, reconnect and privacy requests

13. **Uninstall the app** in the Shopify admin. The DSS forwards `app/uninstalled` to `POST /stores/uninstalls`: the
    store shows as disconnected, the admins get `StoreDisconnected`, and the store is on the admin portal's
    "Buyer data to remove".
14. **Reconnect.** Install the app again from the listing. The confirmation asks to reconnect the existing store, and
    the claim moves the install onto it at once, without the form. The shipment syncs held back while it was
    disconnected are sent again.
15. **`shop/redact`** arrives 48 hours after an uninstall. On a store that is still disconnected it schedules the
    removal of the buyers' data (see the monolith's `docs/shopify-privacy-requests.md`). Whether it still arrives
    after a reinstall within those 48 hours is unconfirmed: reinstall within 48 hours once and look for it.
16. **`customers/data_request`.** Request a customer's data from the customer's page in the store's admin. The admin
    portal's "Shopify privacy requests" lists the request, waiting for an admin, and the admins are told.
17. **`customers/redact`.** Erase a customer's personal data from the same page. Shopify sends it 10 days later, and
    holds it back for a customer who ordered in the past six months. A request that names none of the store's orders
    is completed at once. One that names orders schedules their removal a week out.
18. **Each topic's signature.** Send each compliance topic once from the Shopify CLI (`shopify app webhook trigger`,
    signed with the app's client secret). Each is answered `200` and recorded; one for a shop that is no store is
    completed at once.

## Open questions only a real shop answers

### A wrong client secret might look like a revoked refresh token

The DSS takes only Shopify's `401` with `{"error": "invalid_request"}` as a final refusal of a refresh token. If
Shopify gives a wrong client secret the same answer, every refresh after a mistake in the DSS's secret looks like a
revoked token, and the monolith clears the store's tokens. Its job stops after three such refusals in one run and logs
at `error`, which limits the damage to three stores every five minutes.

To find out, without touching any store's token, ask Shopify's token endpoint twice with a refresh token that does
not exist. Once with the app's real client secret and once with a wrong one, both form-encoded as the DSS sends them:

```bash
read -rs CLIENT_SECRET   # the real one first, then anything else
curl -s -w '\n%{http_code}\n' "https://<dev-store>.myshopify.com/admin/oauth/access_token" \
  --data-urlencode "client_id=<public app client id>" \
  --data-urlencode "client_secret=$CLIENT_SECRET" \
  --data-urlencode "grant_type=refresh_token" \
  --data-urlencode "refresh_token=no-such-token"
```

- **The wrong secret gets another status, or another `error`:** the DSS tells the two apart already, and nothing needs
  to change.
- **Both get `401` with `invalid_request`:** treat it as the same answer. Either the DSS stops calling Shopify while
  its own credentials are refused, or the job's limit (`REFUSALS_CLEARED_PER_RUN` in the monolith) goes down to one
  store per run.

### Authorizing the app again may end the store's refresh token

When OAuth runs again for a shop that is a connected store already (a change of scopes, or a merchant reconnecting),
the new token goes to the pending installs, not to the store. If Shopify ends the store's old refresh token when it
issues the new one, the store's next refresh is refused and it disconnects, unless a signed-in user confirms the link
in time.

1. Connect a store, and let the job refresh its token once (check 11).
2. Start OAuth again without uninstalling: open `https://dss.dropnext.com/install?shop=<dev-store>.myshopify.com`,
   and do not confirm the link that follows.
3. Wait for the job's next refresh of the store, at most 40 minutes later.
   - **The refresh works:** nothing needs to change.
   - **It is refused:** the pending install endpoint (`PUT /pending-installations`) should store the new token on the
     existing store directly, matched by its Shopify shop ref.
