import com.androidharness.tetherfi.core.Policy;

/** Host-side assert test for zero-trust evaluation order. Run: java PolicyTest (see README). */
public final class PolicyTest {
    static int passed = 0;
    static void check(String name, Object got, Object want) {
        if (!want.equals(got)) throw new AssertionError(name + ": got " + got + " want " + want);
        passed++; System.out.println("ok - " + name);
    }

    public static void main(String[] args) {
        Policy p = new Policy();

        // New device: BLOCKED by default (PENDING)
        check("new device pending", p.evaluate("192.168.49.2", "aa:bb:cc:dd:ee:02", "example.com"), Policy.Result.UNAPPROVED);

        // Approve -> allowed
        Policy.Client c = p.find("192.168.49.2", "aa:bb:cc:dd:ee:02");
        p.setStatus(c, Policy.Status.APPROVED, "");
        check("approved allowed", p.evaluate("192.168.49.2", "aa:bb:cc:dd:ee:02", "example.com"), Policy.Result.APPROVED);

        // Domain blocklist applies after approval
        p.settings.blockedDomains.add("ads.example.com");
        check("domain blocked", p.evaluate("192.168.49.2", "aa:bb:cc:dd:ee:02", "x.ads.example.com"), Policy.Result.DOMAIN_BLOCKED);

        // Quota: 1MB/day, exceed -> blocked; approval persists across 'reconnect' (same id)
        c.quotaMb = 1;
        p.recordBytes(c, 2L * 1024 * 1024);
        check("quota exceeded", p.evaluate("192.168.49.2", "aa:bb:cc:dd:ee:02", "example.com"), Policy.Result.QUOTA_EXCEEDED);
        c.quotaMb = 0;
        check("approval persists on reconnect", p.evaluate("192.168.49.2", "aa:bb:cc:dd:ee:02", "example.com"), Policy.Result.APPROVED);

        // Kill-switch beats approval
        p.settings.killSwitch = true;
        check("kill-switch beats approved", p.evaluate("192.168.49.2", "aa:bb:cc:dd:ee:02", "example.com"), Policy.Result.KILL_SWITCH);

        // Ban beats everything, incl. kill-switch state
        p.setStatus(c, Policy.Status.BANNED, "abuse");
        check("ban first", p.evaluate("192.168.49.2", "aa:bb:cc:dd:ee:02", "example.com"), Policy.Result.BANNED);
        p.settings.killSwitch = false;

        // Manually blocked -> banned result
        p.setStatus(c, Policy.Status.BLOCKED, "");
        check("manually blocked", p.evaluate("192.168.49.2", "aa:bb:cc:dd:ee:02", "example.com"), Policy.Result.BANNED);

        // IP-only identity when MAC unknown/randomized placeholder
        Policy p2 = new Policy();
        check("ip-only new pending", p2.evaluate("192.168.49.9", "", "example.com"), Policy.Result.UNAPPROVED);
        check("placeholder mac falls back to ip", Policy.clientId("10.0.0.5", "02:00:00:00:00:00"), "10.0.0.5");

        System.out.println("PASS " + passed + " checks");
    }
}
