"""Print totals, skips and failures from the last Gradle test run."""
import glob, os, sys, xml.etree.ElementTree as E
root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "build", "test-results", "test")
tests = skipped = 0
bad = []
for f in glob.glob(os.path.join(root, "*.xml")):
    for case in E.parse(f).getroot().iter("testcase"):
        tests += 1
        name = f"{case.get('classname')}.{case.get('name')}"
        if case.find("skipped") is not None:
            skipped += 1
            print("skipped:", name)
        for kind in ("failure", "error"):
            node = case.find(kind)
            if node is not None:
                bad.append(f"{name}: {(node.get('message') or '').splitlines()[0] if node.get('message') else node.get('type')}")
print(f"{tests} tests, {len(bad)} failed, {skipped} skipped")
for line in bad:
    print("FAILED", line)
sys.exit(bool(bad) or not tests)
