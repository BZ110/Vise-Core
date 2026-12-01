package org.albi.core.dashboard;

final class DashboardPages {
    private DashboardPages() {}

    static String signIn(String error) {
        return layout("Sign in", "", """
                <main class="panel auth-panel">
                  <h1>Sign in</h1>
                  <p>Enter your dashboard password to view this server.</p>
                  %s
                  <form method="post" action="/login" class="credentials">
                    <label for="password">Dashboard password</label>
                    <input id="password" name="password" type="password" autocomplete="current-password" required>
                    <button type="submit" class="button primary">Sign in</button>
                  </form>
                </main>
                """.formatted(error(error)));
    }

    static String setup(String error) {
        return layout("Set your password", signOut(), """
                <main class="panel auth-panel">
                  <h1>Set your password</h1>
                  <p>Replace the initial password to finish setting up dashboard access.</p>
                  %s
                  <form method="post" action="/setup" class="credentials">
                    <label for="password">New password</label>
                    <input id="password" name="password" type="password" autocomplete="new-password"
                           minlength="%d" aria-describedby="password-hint" required>
                    <small id="password-hint">Use 16 to 128 characters. Save the new password somewhere private.</small>
                    <label for="confirmation">Confirm new password</label>
                    <input id="confirmation" name="confirmation" type="password" autocomplete="new-password" required>
                    <button type="submit" class="button primary">Set password</button>
                  </form>
                </main>
                """.formatted(error(error), DashboardPasswords.MIN_LENGTH));
    }

    private static String layout(String title, String action, String body) {
        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>%s | Vise Core</title>
                  <link rel="stylesheet" href="/dashboard.css">
                </head>
                <body>
                  <header class="site-header">
                    <div class="header-inner">
                      <a class="brand" href="/">Vise Core</a>
                      %s
                    </div>
                  </header>
                  %s
                </body>
                </html>
                """.formatted(title, action, body);
    }

    private static String signOut() {
        return """
                <form method="post" action="/logout"><button type="submit" class="secondary">Sign out</button></form>
                """;
    }

    private static String error(String message) {
        return message.isEmpty() ? "" : "<p class=\"error\" role=\"alert\">" + escape(message) + "</p>";
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

}
