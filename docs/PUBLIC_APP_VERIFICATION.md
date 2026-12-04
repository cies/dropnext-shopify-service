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

1. **The app's configuration is released**, right after the DSS that answers `/oauth/callback` a `404` for the public
   app is deployed: until the TOML without `use_legacy_install_flow` is out, Shopify still runs the code grant, which
   then fails. `shopify.app.toml` holds the public app's `client_id`, and a human ran `shopify app deploy`. The Partner
   Dashboard shows `https://dss.dropnext.com/app` as the app URL, the scopes of `ShopifyAccessScope`, and the three
   compliance topics at `https://dss.dropnext.com/webhooks/shopify`. Note whether `shopify app deploy` accepts the
   file without `[auth] redirect_urls`: if it does, the entry (which nothing redirects to any more) can go.
2. **Protected customer data is granted.** The Level 2 fields the order import reads (the shipping name, address and
   phone, and the buyer's e-mail) are requested and approved in the Partner Dashboard. Without that, Shopify answers
   them as `null` (see check 12).
3. **Both services started.** The monolith logs `Ready to accept HTTP requests`, so it found
   `SHOPIFY_APP_LISTING_URL` and `SHOPIFY_SHOP_LINK_KEY`. The DSS's `/health` answers `200`.
   The two secrets hold the same `SHOPIFY_SHOP_LINK_KEY`: a link signed with another key fails check 6.

## The install

4. **"Add Shopify store"** on Settings › Stores explains the round trip and links to the listing.
   The link opens the listing.
5. **Install from the listing.** Shopify asks for the scopes, installs the app itself and opens it in the shop's
   admin. The page shows "Connecting <shop> to DropNext…" for a moment, then reloads, says the store is not connected
   to DropNext yet, and shows "Finish in DropNext". The browser console shows no CSP violation. The DSS logs
   `Token exchanged reason=no_store` and no "non-expiring token" error, and the DSS API log has a
   `PUT /pending-installations` with status `200`.
5a. **No second exchange.** Reload the app in the admin, and open it in a second tab: the page awaits the claim both
   times, and the DSS logs no second `Token exchanged` (a second exchange would retire the first token). Later, on the
   connected store of check 7, open the app again: no `Token exchanged` either.
5b. **Outside the admin.** Open `https://dss.dropnext.com/app` with a query copied from the admin into a tab of its own:
   the page says to open DropNext from the Shopify admin, and nothing is exchanged.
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
    of finishing. The install is gone from the list. Opening the app in that shop's admin exchanges a token again
    (`Token exchanged reason=no_store`) and offers "Finish in DropNext" once more.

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
14. **Reconnect.** Install the app again from the listing. The app opens in the admin and exchanges a token
    (`Token exchanged reason=no_token`: the uninstall dropped the store's), and "Finish in DropNext" leads to a
    confirmation that asks to reconnect the existing store. The claim moves the install onto it at once, without the
    form. The shipment syncs held back while it was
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

### Does a scope added later take a new token?

Shopify keeps one current token per app and shop: a new one, from a token exchange or a code grant, retires the one
before. So the DSS never exchanges while a store's token works and its grant is complete, and a store whose token works
but lacks a scope gets the exchanged token directly (`PUT /stores/api-key`), as the exchange just retired its old one.

What is open is whether that exchange is needed at all. When a scope is added to `ShopifyAccessScope` and
`shopify.app.toml`, Shopify asks a merchant who has the app to approve it the next time they open the app. Whether the
token the store already holds then carries the new scope is not documented.

The next time a scope is added, after the DSS is deployed and the TOML released, open the app on a connected
development store and approve the update:

- **The page says Connected, and the DSS logs no `Token exchanged`:** the held token carries the new scope, and the
  store never needed a new one.
- **The DSS logs `Token exchanged reason=grant_incomplete`, and the page then says Connected:** the token needed the
  exchange, which put the new token on the store. Check that the store's next refresh works (check 11).
- **The page says Shopify has not granted DropNext all the access it needs:** the exchange answered a token without
  the scope. Find out why before releasing the change to merchants.
