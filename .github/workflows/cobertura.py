#!/usr/bin/env python3
"""Joins JaCoCo's coverage reports into one in Cobertura's format, the only one GitHub takes.

Usage, from the top of the repository: cobertura.py <cobertura.xml> <source folder>=<jacoco.xml> ...
A source folder may come more than once: a line counts as covered when any of its reports covers it.
"""
import os
import sys
import xml.etree.ElementTree as ET


def rate(covered, valid):
    return f"{covered / valid:.4f}" if valid else "1"


def read(reports):
    """{file: {line: (covered, branches taken, branches)}}"""
    files = {}
    for folder, report in reports:
        for package in report.iter("package"):
            for source in package.findall("sourcefile"):
                path = f"{folder}/{package.get('name')}/{source.get('name')}"
                # JaCoCo also lists generated code; only files of the repository are kept.
                if not os.path.isfile(path):
                    continue
                lines = files.setdefault(path, {})
                for line in source.findall("line"):
                    taken = int(line.get("cb"))
                    now = int(line.get("ci")) > 0, taken, taken + int(line.get("mb"))
                    before = lines.get(int(line.get("nr")), now)
                    lines[int(line.get("nr"))] = tuple(map(max, before, now))
    return {path: lines for path, lines in files.items() if lines}


def rates(files):
    lines = [line for file in files for line in file.values()]
    covered, taken, branches = (sum(line[i] for line in lines) for i in range(3))
    return {"line-rate": rate(covered, len(lines)), "branch-rate": rate(taken, branches)}, (covered, len(lines), taken, branches)


def write(files):
    numbers, (covered, valid, taken, branches) = rates(files.values())
    root = ET.Element("coverage", {**numbers, "lines-covered": str(covered), "lines-valid": str(valid),
        "branches-covered": str(taken), "branches-valid": str(branches), "complexity": "0", "version": "1", "timestamp": "0"})
    ET.SubElement(ET.SubElement(root, "sources"), "source").text = "."
    packages = ET.SubElement(root, "packages")
    for folder in sorted({os.path.dirname(path) for path in files}):
        inside = {path: lines for path, lines in sorted(files.items()) if os.path.dirname(path) == folder}
        package = ET.SubElement(packages, "package", {"name": folder, **rates(inside.values())[0], "complexity": "0"})
        classes = ET.SubElement(package, "classes")
        for path, lines in inside.items():
            file = ET.SubElement(classes, "class", {"name": os.path.basename(path), "filename": path, **rates([lines])[0], "complexity": "0"})
            ET.SubElement(file, "methods")
            out = ET.SubElement(file, "lines")
            for number, (hit, taken, branches) in sorted(lines.items()):
                item = ET.SubElement(out, "line", number=str(number), hits=str(int(hit)), branch="true" if branches else "false")
                if branches:
                    item.set("condition-coverage", f"{100 * taken // branches}% ({taken}/{branches})")
    return root


if __name__ == "__main__":
    target, *pairs = sys.argv[1:]
    reports = [(folder.rstrip("/"), ET.parse(path).getroot()) for folder, path in (pair.split("=", 1) for pair in pairs)]
    result = write(read(reports))
    if result.get("lines-valid") == "0":
        sys.exit("no line of the sources is in the reports")
    ET.ElementTree(result).write(target, encoding="utf-8", xml_declaration=True)
    print(f"lines {result.get('lines-covered')} of {result.get('lines-valid')}, branches {result.get('branches-covered')} of {result.get('branches-valid')}")
