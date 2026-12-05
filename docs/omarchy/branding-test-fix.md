# Branding test: scope the "no remote URLs" assertion to the served page

Branch `fix/branding-test` (commit `0534fee`, not pushed). One file changed.

## Why

`TensorFoldBrandingTest` asserted that `qwen-demo-server.py` contains no `https://` at all. The agent's
system prompt in that file now names a feed endpoint (`https://hnrss.org/frontpage`) as an example of
what the agent should curl — that is the agent using the network, not the served page pulling a
resource. The intent is that the **served page** stays dependency-free, so the check must ignore the
prompt's own source span, exactly as `docs/omarchy/tools/ai-mode-test.sh` check 14 already does.

## Diff

```diff
@@ -65,6 +65,15 @@ class TensorFoldBrandingTest {
     private fun hex(argb: Int): String = String.format(Locale.US, "#%06X", argb and 0xFFFFFF)

+    /** Everything except the system prompt's own source span: the prompt may name an endpoint for the
+     *  agent to curl, the served page must load nothing remote. */
+    private fun withoutSystemPrompt(source: String): String {
+        val start = source.indexOf("AGENT_SYSTEM_PROMPT = (")
+        if (start < 0) return source
+        val end = source.indexOf("\n)\n", start).let { if (it < 0) source.length else it }
+        return source.substring(0, start) + source.substring(end)
+    }
+
@@ -134,7 +143,10 @@ class TensorFoldBrandingTest {
-        assertFalse(serverPy.contains("https://"), "Chat page must stay dependency-free with no remote URLs")
+        assertFalse(
+            withoutSystemPrompt(serverPy).contains("https://"),
+            "Chat page must stay dependency-free with no remote URLs",
+        )
         assertFalse(serverPy.contains("@import"), "Chat page must not fetch external CSS or fonts")
```

The `@import` assertion and everything else are untouched.

## Counterfactual (the assertion still bites)

`qwen-demo-server.py`: the prompt span runs from char 1902 (`AGENT_SYSTEM_PROMPT = (`) to 6203 (the
`\n)\n` after it). Inside that span: one line with `https://`
(`curl -s https://hnrss.org/frontpage | sed -n ...`). Outside it: zero `https://` lines, zero
`@import`. So the old assertion failed on the prompt's own example and the new one passes on real page
content — a remote URL added to the HTML/CSS outside the prompt would still fail it.

## Proof

Environment: `PATH` with mise shims, `GRADLE_USER_HOME` r7 scratch home, `ANDROID_HOME=$HOME/Android/Sdk`,
`ANDROID_USER_HOME=/home/phil/.config/.android`, under
`flock -w 3600 $HOME/.hermes/cache/scratch/omarchy/r10/gradle.lock`.

```sh
./gradlew -Dorg.gradle.jvmargs='-Xmx4g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8' :app:test
```

```
> Task :app:testOmdroidDebugUnitTest
> Task :app:testOmdroidReleaseUnitTest
> Task :app:testTensorfoldDebugUnitTest
> Task :app:testTensorfoldReleaseUnitTest
> Task :app:test
BUILD SUCCESSFUL in 32s
```

Test counts, from `app/build/test-results/*/TEST-*.xml`:

| task | tests | failures | errors | skipped |
|---|---|---|---|---|
| testOmdroidDebugUnitTest | 506 | 0 | 0 | 8 |
| testOmdroidReleaseUnitTest | 506 | 0 | 0 | 8 |
| testTensorfoldDebugUnitTest | 506 | 0 | 0 | 8 |
| testTensorfoldReleaseUnitTest | 506 | 0 | 0 | 8 |

`TEST-com.phoshdroid.app.ai.TensorFoldBrandingTest.xml`:
`tests="8" skipped="0" failures="0" errors="0"` (testOmdroidDebugUnitTest).

Full log: `/home/phil/.hermes/cache/scratch/omdroid-ime/brandtest-gradle.log`.

## Environment note

The worktree's submodules were empty, so the first `:app:test` failed at configuration
(`No matching variant of project :termux-shared was found` / `:termux-x11-app`). Fixed with
`git submodule update --init --recursive` in the worktree, which checked out `termux-app` 3e3b93a and
`termux-x11` 8f0f02e — the commits this worktree's index pins. No submodule pointer changed; the
superproject is clean apart from this report file.

## Commit

```
0534fee3527f78aca02a3130e30df774b4b0eebe  0534fee
test(ai): the page must load nothing remote; the prompt may name an endpoint
```

Not pushed, no PR, no version bump. This report file is written but left uncommitted, per the brief's
exact `git add` line naming only the test file.
