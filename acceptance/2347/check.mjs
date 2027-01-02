// Compiles the real SvgSecurity class and exercises it. Since saiku#2792 it uses SecureXml, which needs two
// libraries of the build to compile; the build of the launcher has put them in the local Maven repository.
// A refusal is an SvgExportException (HTTP 400) since then, no longer an IllegalArgumentException.
import { execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, readdirSync, writeFileSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { delimiter, dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const src = join(root, 'saiku-core/saiku-web/src/main/java/org/saiku/web/svg/SvgSecurity.java');
const out = mkdtempSync(join(tmpdir(), 'svgsec-'));
const jar = (group, name, major) => {
  const dir = join(homedir(), '.m2/repository', group, name);
  const jars = (existsSync(dir) ? readdirSync(dir) : [])
    .filter((version) => version.startsWith(major))
    .map((version) => join(dir, version, `${name}-${version}.jar`))
    .filter((path) => existsSync(path));
  if (!jars.length) throw new Error(`${name} ${major}x is not in ${dir}; build the launcher first`);
  return jars[0];
};
const classpath = [jar('org/jdom', 'jdom2', '2.'), jar('jakarta/xml/bind', 'jakarta.xml.bind-api', '4.')].join(delimiter);
const sources = ['saiku-web', 'saiku-service'].map((m) => join(root, 'saiku-core', m, 'src/main/java')).join(delimiter);
execFileSync('javac', ['-cp', classpath, '-sourcepath', sources, '-d', out, src], { stdio: 'inherit' });

const runner = join(out, 'Check.java');
writeFileSync(
  runner,
  `import org.saiku.web.svg.SvgExportException;
import org.saiku.web.svg.SvgSecurity;
public class Check {
  static boolean rejects(String s) {
    try { SvgSecurity.requireSafe(s); return false; } catch (SvgExportException e) { return true; }
  }
  public static void main(String[] a) {
    int bad = 0;
    String[] mustReject = {
      "<svg><style>@import \\"http://evil/x.css\\";</style></svg>",
      "<svg><style>@import 'http://evil/x.css';</style></svg>",
      "<svg><style>@import \\"file:///etc/passwd\\";</style></svg>",
      "<svg><style>@IMPORT   \\"//evil/x.css\\";</style></svg>",
      "<svg><style>@import url(http://evil/x.css);</style></svg>",
      "<?xml-stylesheet href=\\"http://evil/x.css\\" type=\\"text/css\\"?><svg/>"
    };
    for (String s : mustReject) if (!rejects(s)) { System.err.println("C1/C2 not rejected: " + s); bad++; }
    String ok = "<svg xmlns=\\"http://www.w3.org/2000/svg\\"><style>.a{fill:red}</style><path d=\\"M0 0\\"/></svg>";
    if (rejects(ok)) { System.err.println("C3 legit SVG rejected"); bad++; }
    System.exit(bad == 0 ? 0 : 1);
  }
}`
);
try {
  execFileSync('java', ['-cp', [out, classpath].join(delimiter), runner], { stdio: 'inherit' });
} catch {
  process.exit(1);
}
process.stdout.write('SvgSecurity rejects @import and xml-stylesheet, accepts self-contained SVG\n');
