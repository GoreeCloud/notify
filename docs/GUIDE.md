# Using Notify

Notify brings alerts from your own servers and services to your phone. This page is for people who use the app. If you run the server, see [Install Notify](../deploy/README.md).

## Start

1. The person who runs your server gives you an address and an account. You cannot make an account yourself.
2. Open the app, type the address and sign in. Your browser opens for that.
3. Allow notifications, and allow Notify to work while the phone sleeps. Without the second one, alerts can be late.
4. Choose your sources. **Nothing can reach you until you turn it on.**

You can go through this again under **Settings > Setup and tips**. It changes nothing by itself.

## Alerts

- **The inbox** is a timeline, newest first. Red needs you now, amber needs a look, and the rest is for information.
- **Tap an alert** to read all of it. After that it counts as read. The two checks at the top mark everything as read.
- Alerts that arrived while your phone was off or without a connection appear as soon as it is back.
- **On the lock screen** Android shows only "New alert", without the words.

## Sources

Each source and topic has its own switch. Turning one off stops its alerts at once, but your server still keeps them in the inbox. How loud a source is, you choose in Android: **Settings > Sounds**.

## Quiet hours

Alerts wait during these hours and arrive afterwards. This counts for **every** alert, also a critical one, and for all of your devices. To let an important source through, open **Sources** and turn on "Also during quiet hours" for it.

## Devices and widgets

- **Devices** lists every phone and tablet that receives your alerts, and lets you remove one. For a lost phone, also tell the person who runs your server, because removing it does not sign it out.
- **Widgets:** press and hold an empty place on your home screen and choose Widgets, then Notify. A widget shows what your alerts say only if you allow it when you place it.

## When alerts are late or missing

Open **Settings > Help > Check this phone**. It looks at everything an alert has to pass and marks what holds it back.

| It says | What to do |
| --- | --- |
| Notifications: off for Notify | Tap Allow |
| Android may delay alerts | Tap Allow. Some phones have a second battery setting for each app. Set Notify to unrestricted there |
| Can't reach your server | Check your connection. Some servers can only be reached from home or through a VPN |
| Your sign-in has ended | Sign in again from the inbox. Your alerts are kept |
| No source can reach this phone yet | Tap Choose and turn one on |
| Quiet now | Wait until the end, or change your quiet hours |

If everything is fine, tap **Send a test alert**. It should arrive within seconds, also during quiet hours. If it arrives but your real alerts do not, the source did not send any. Ask the person who runs it.

## Your privacy

- Your alerts go from your server to your phone. No other company is in between, and Notify contains no ads and no tracking.
- The person who runs your server can see what is on it, including your alerts.
- Your sign-in is stored encrypted on the phone. Signing out removes it, and the alerts on the phone too. The ones on your server stay.
- Notify has no AI feature. What you set up under **Settings > AI** is used by nothing in this app.

## Something is wrong with Notify

- **Ask first** the person who runs your server.
- **A security flaw:** use **Settings > Help > Report a security flaw**. It opens a private form on GitHub, for which you need an account there. Only the makers of Notify can read it. Please do not write about it in public.
