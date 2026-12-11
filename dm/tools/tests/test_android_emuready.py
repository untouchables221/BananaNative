"""The launcher's community reports from EmuReady (android/README.md "Community reports"): the API client (EmuReady.java), the sign-in through Clerk's native API
(EmuReadyAuth.java) and the shared settings snapshot (Community.java) on the JVM with android/app/src/jvmtest's EmuReadyJvmTest and answers recorded from
emuready.com (android/app/src/jvmtest/emuready: trimmed, players' names and notes replaced); and source checks on the Android side (CommunityUi.java): it talks to
EmuReady's two hosts only, logs no token, shares none of the Extra environment's lines, and is the game page's Community tab. Skipped without a JDK."""
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
SRC = REPO / 'android/app/src/main/java/dev/nxnative/android'
TEST = REPO / 'android/app/src/jvmtest/java/dev/nxnative/android/EmuReadyJvmTest.java'
FIXTURES = REPO / 'android/app/src/jvmtest/emuready'
PLAIN = ['Json.java', 'EmuReady.java', 'EmuReadyAuth.java', 'Community.java', 'Recommend.java', 'Readiness.java', 'Words.java']


@unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'no JDK')
class EmuReadyJvm(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        subprocess.run(['javac', '-Xlint:all', '-Werror', '-encoding', 'UTF-8', '-d', cls.tmp.name, *(str(SRC / f) for f in PLAIN), str(TEST)],
                       check=True, capture_output=True, text=True)

    @classmethod
    def tearDownClass(cls): cls.tmp.cleanup()

    def test_client_signin_snapshot(self):
        r = subprocess.run(['java', '-Dstdout.encoding=UTF-8', '-cp', self.tmp.name, 'dev.nxnative.android.EmuReadyJvmTest', str(FIXTURES)],
                           capture_output=True, text=True, encoding='utf-8')
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertTrue(r.stdout.startswith('ok '), r.stdout)


class CommunitySource(unittest.TestCase):
    ui = (SRC / 'CommunityUi.java').read_text(encoding='utf-8')
    auth = (SRC / 'EmuReadyAuth.java').read_text(encoding='utf-8')
    api = (SRC / 'EmuReady.java').read_text(encoding='utf-8')
    comm = (SRC / 'Community.java').read_text(encoding='utf-8')

    def test_only_emuready_hosts(self):
        self.assertIn('HOSTS = new LinkedHashSet<>(Arrays.asList(EmuReady.HOST, "clerk.emuready.com"))', self.ui)
        self.assertIn('!"https".equals(u.getProtocol()) || !HOSTS.contains(u.getHost())', self.ui)
        self.assertIn('setInstanceFollowRedirects(false)', self.ui)
        self.assertIn('FAPI = "https://clerk.emuready.com"', self.auth)
        for url in re.findall(r'"(https?://[^"]+)"', self.api + self.auth):
            self.assertRegex(url, r'^https://(www|accounts|clerk)\.emuready\.com(/|$)', url)

    def test_no_secret_in_logs(self):
        # one log call: a failed call's operation, HTTP status and error code (EmuReady.failure), never a token or the server's text
        one = 'android.util.Log.w("nxnative", EmuReady.failure(op, e));'
        self.assertEqual(self.ui.count(one), 1)
        for name, t in (('CommunityUi', self.ui.replace(one, '')), ('EmuReadyAuth', self.auth), ('EmuReady', self.api)):
            self.assertIsNone(re.search(r'\b(Native\.note|Log\.[dewiv]|System\.out|printStackTrace)\b', t), name)

    def test_details_failure(self):
        # Details never shows the site's text: a failed read is the app's words, its settings' failure has Retry and no working Apply
        fill = re.search(r'private static void fillDetails\(.*?\n    }\n', self.ui, re.S).group(0)
        self.assertIn('api(a).details(brief)', fill)
        self.assertNotIn('why(', fill)
        self.assertNotIn('getMessage', fill)
        self.assertIn('community_settings_failed', fill)
        self.assertIn('community_try_again', fill)
        self.assertIn('apply.setEnabled(false)', fill)
        self.assertIn('community_details_partial', fill)
        load = re.search(r'private static void load\(.*?\n    }\n', self.ui, re.S).group(0)
        self.assertIn('error = whyRead("reports.lookup", e)', load, 'a failed lookup is not shown as the site\'s text')

    def test_failures_in_own_words(self):
        # every failure the player sees is a kind of EmuReady.kind in the app's words, logged once (why / whyRead), never the site's or Clerk's text
        self.assertNotRegex(self.ui, r'\bwhy\(e\)|whyRead\(e\)', 'every failure names its operation for the log')
        # the app's own messages are EmuReady.Plain; the one plain IOException is the host guard, which the player reads as a failure on the way (OTHER)
        self.assertEqual(re.findall(r'throw new IOException\((.{0,30})', self.ui), ['"not an EmuReady address: " + '])
        text = re.search(r'private static String text\(IOException e\) \{.*?\n    }\n', self.ui, re.S).group(0)
        self.assertEqual(text.count('getMessage'), 1)
        self.assertIn('case OWN: return e.getMessage();', text, 'only the app\'s own message is shown as it is')
        kinds = re.search(r'enum Failure \{(.*?)\n    }', self.api, re.S).group(1)
        for k in re.findall(r'\b([A-Z][A-Z_]+)\b', re.sub(r'//.*', '', kinds)):
            if k != 'OTHER': self.assertIn(f'case {k}:', text, k)

    def test_token_kept_encrypted(self):
        self.assertIn('"AndroidKeyStore"', self.ui)
        self.assertIn('AES/GCM/NoPadding', self.ui)
        self.assertNotRegex(self.auth, r'"password"\s*,\s*password\).*save', 'the password is never kept')

    def test_snapshot_shares_no_environment(self):
        for t in (self.ui, self.comm):
            self.assertNotRegex(t, r'gameEnv|layerEnv|env\.txt|DM_VK_DRIVER=')
        snap = re.search(r'static Community\.Snapshot snapshot\(.*?\n    }', self.ui, re.S).group(0)
        self.assertNotIn('Folder', snap)
        self.assertNotIn('Dir', snap)
        self.assertIn('removeIf("unset"::equals)', snap, 'a cap the player never set is not shared')

    def test_applied_report(self):
        undo = re.search(r'static void undo\(Context c, String titleId\) \{.*?\n    }', self.ui, re.S).group(0)
        self.assertIn('gameKey(APPLIED, titleId)', undo, 'Undo forgets which report was applied')
        self.assertIn('canUndo(c, titleId)', re.search(r'static EmuReady\.Listing applied\(Context c, String titleId\) \{.*?\n    }', self.ui, re.S).group(0),
                      'the Applied tag lasts only while Undo can put the settings back')
        card = re.search(r'private static void card\(.*?\n    }', self.ui, re.S).group(0)
        self.assertIn('community_applied_tag', card)
        self.assertIn('applyReport(a, g.titleId, l, null, again)', card, 'a card applies through the same path as Details')
        self.assertEqual(self.ui.count('apply(a, titleId, p);'), 1, 'one place applies a report')

    def test_applied_look(self):
        # Design B (work/emuready/APPLIED-DESIGNS.md): the applied report is one box with a banner, a line and the card, and the card's own button reads Undo
        page = re.search(r'static void page\(MainActivity a.*?\n    }\n', self.ui, re.S).group(0)
        card = re.search(r'private static void card\(.*?\n    }', self.ui, re.S).group(0)
        self.assertIn('community_applied_banner', page, 'the applied report is introduced by its banner')
        self.assertIn('community_applied_banner_text', page)
        self.assertIn('Ui.divider(a)', page, 'the banner, a line and the report are one box')
        self.assertNotIn('R.string.community_undo,', page, 'design B has no separate Undo row')
        self.assertIn('on.id.equals(l.id)', card, 'the applied report is the one Undo is offered for')
        self.assertIn('community_undo_short', card, 'the applied report\'s own card undoes it')
        self.assertIn('community_undo_short), Ui.Kind.PRIMARY', card, 'its Undo is the yellow primary button')
        self.assertIn('undo(a,', card)

    def test_share_game_version(self):
        # the game version a report carries is the game's own (its control data, the edition that plays), typed only when the game has none
        form = re.search(r'private static void shareForm\(.*?\n    }\n', self.ui, re.S).group(0)
        self.assertIn('GameMeta.load(a, g, m ->', form)   # the game page's own read: the edition that plays (Edition.on, metadataProgram)
        self.assertIn('community_game_version_from', form)

    def test_settings_vocabulary(self):
        self.assertIn('new ArrayList<>(Recommend.SETTINGS)', self.comm)
        self.assertIn('l.remove(Recommend.DRIVER)', self.comm)

    def test_tab(self):
        gs = (SRC / 'GameSettings.java').read_text(encoding='utf-8')
        self.assertIn('new String[] {PERFORMANCE, GAME, COMMUNITY, SAVES, STORAGE}', gs)
        self.assertIn('if (tab.equals(COMMUNITY)) { CommunityUi.page(a, content, g, again); return; }', gs)
        self.assertEqual(gs.count('tabKeys('), 3, 'one list of tabs: its definition, build and stepTab')

    def test_off_until_turned_on(self):
        page = re.search(r'static void page\(MainActivity a.*?\n    }\n', self.ui, re.S).group(0)
        self.assertLess(page.index('if (!on(a))'), page.index('account(a, content'), 'nothing is asked of the site before the player turns the tab on')
        self.assertLess(page.index('if (!on(a))'), page.index('load(a, g, again)'))

    def test_readme(self):
        r = (REPO / 'android/README.md').read_text(encoding='utf-8')
        self.assertIn('### Community reports', r)


if __name__ == '__main__':
    unittest.main()
