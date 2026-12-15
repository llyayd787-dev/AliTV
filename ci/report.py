import glob
import xml.etree.ElementTree as ET

for path in glob.glob("app/build/outputs/androidTest-results/connected/**/*.xml", recursive=True):
    for case in ET.parse(path).getroot().iter("testcase"):
        bad = case.findall("failure") + case.findall("error")
        print(("FAIL " if bad else "PASS ") + case.get("name") + " " + case.get("time", ""))
        for item in bad:
            print("\n".join((item.text or item.get("message", "")).splitlines()[:25]))
