
// Host test for ProbeRedirect and ProbeName. The cases and copy match Android's ProbeRedirectTest.
var failures = 0
let health = URL(string: "https://example.com/api/health")!
func expect(_ status: Int, _ location: String?, _ want: String) {
    let got = ProbeRedirect.message(status: status, location: location, from: health)
    if got != want { failures += 1; print("FAIL \(location ?? "nil"): got \(got), want \(want)") }
}
func redirects(_ origin: String) -> String { "That address redirects to \(origin) — use that address instead." }
let notHasht = "That address doesn't look like a Hasht server."

expect(301, "https://chat.example.com/api/health", redirects("https://chat.example.com"))
expect(302, "https://chat.example.com:443/x?y#z", redirects("https://chat.example.com"))
expect(308, "https://chat.example.com:8443/", redirects("https://chat.example.com:8443"))
expect(307, "//chat.example.com/api/health", redirects("https://chat.example.com"))
expect(301, "https://Chat.Example.COM./", redirects("https://chat.example.com"))
expect(301, "https://[::1]:8443/", redirects("https://[::1]:8443"))
expect(301, "http://example.com/api/health", redirects("http://example.com"))
expect(301, "/login", notHasht)
expect(302, "https://example.com:443/api/health/", notHasht)
expect(302, nil, "That server returned 302.")
expect(302, "  ", "That server returned 302.")
expect(303, "mailto:admin@example.com", "That server returned 303.")

// ProbeName: the same cases as Android's ProbeRedirectTest.probeName*.
func check(_ ok: Bool, _ what: String) { if !ok { failures += 1; print("FAIL \(what)") } }
let unwanted = ProbeName(wanted: false)
var began = Date()
check(unwanted.wait() == nil && Date().timeIntervalSince(began) < 0.5, "unwanted name returns at once")
let arrives = ProbeName(wanted: true)
DispatchQueue.global().asyncAfter(deadline: .now() + 0.1) { arrives.finish("Acme") }
began = Date()
check(arrives.wait() == "Acme" && Date().timeIntervalSince(began) < 1, "name returned as it arrives")
arrives.finish("Later")
check(arrives.wait() == "Acme", "first answer wins")
let stalled = ProbeName(wanted: true, start: .now() - (ProbeName.budget - 0.2))
began = Date()
check(stalled.wait() == nil && Date().timeIntervalSince(began) < 1, "stalled name gives up at the budget")
check(ProbeName.budget == 3, "budget is 3 s, as Android")

if failures > 0 { print("\(failures) failure(s)"); exit(1) }
print("probe redirect and name: all passed")
