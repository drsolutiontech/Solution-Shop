# Solution Shop (enter URL)

The full Solution Shop app, but it asks for the site URL on every start. For testing.

- [ ] Upload everything in this folder to the root of its own private GitHub repo
- [ ] Download the `solution-shop-input-url-apk` artifact and install it
- [ ] Enter your URL (a local one like http://192.168.1.10:8000 also works)

Same package as the real shop app, so it **replaces** it on the phone (and the other way round). This keeps Google login and "Continue in app" working.

The update check runs after you open a URL, and only for https sites. Installing an offered update gives you the real shop app.
