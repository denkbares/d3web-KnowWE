#!/usr/bin/env python3
"""Scales the KnowSEC test wiki up towards production size by cloning its generated data pages.

usage: scale_wiki.py <wikicontent dir> <substance batches> <process batches>

The fixture's data pages (S/CC/P/F/SG 9000nnn, their memos and -att dirs) are cloned in batches:
S and CC pages per substance batch b (1..NS), P, F and SG pages per process batch pb (1..NP).
Page number 9000nnn becomes 9bbbnnn. Within a clone all page references, EC and CAS numbers and
names are rewritten consistently, so a cloned process references the clone of its substance.
Substance batch b references process batch ((b-1) % NP) + 1.
"""
import os
import re
import shutil
import sys

DIR, NS, NP = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
assert NS <= 399 and NP <= NS

DATA = re.compile(r"^(S|P|CC|F|SG)9000(\d{3})((?:\+Memo\+\d+)?)(\.txt|-att)$")
REF = re.compile(r"\b(S|P|CC|F|SG)9000(\d{3})\b")
EC = re.compile(r"\b900-(\d{3})-\d\b")
CAS = re.compile(r"\b9000(\d{3})-(\d{2})-\d\b")
SUBSTANCE_BATCH_TYPES = {"S", "CC"}


def cas(body):
    digits = body.replace("-", "")
    s = sum(int(d) * (len(digits) - i) for i, d in enumerate(digits))
    return f"{body}-{s % 10}"


def ec_check(body):
    digits = body.replace("-", "")
    return sum(int(d) * (i + 1) for i, d in enumerate(digits)) % 11


def ec(batch, nnn):
    for first in (100 + batch, 500 + batch):
        body = f"{first:03d}-{nnn}"
        c = ec_check(body)
        if c != 10:
            return f"{body}-{c}"
    raise AssertionError(batch)


def batch_of_target(kind, own_kind, batch):
    """batch of a referenced page, seen from a page of own_kind in batch"""
    if (kind in SUBSTANCE_BATCH_TYPES) == (own_kind in SUBSTANCE_BATCH_TYPES):
        return batch
    if own_kind in SUBSTANCE_BATCH_TYPES:  # substance -> process batch
        return (batch - 1) % NP + 1
    return batch  # process batch pb -> substance batch pb (exists, NP <= NS)


def rewrite(text, own_kind, batch):
    text = REF.sub(lambda m: f"{m.group(1)}9{batch_of_target(m.group(1), own_kind, batch):03d}{m.group(2)}", text)
    # EC/CAS belong to substances: the substance batch is the batch of a substance page itself,
    # the process batch of processes equals the substance batch it references
    text = EC.sub(lambda m: ec(batch, m.group(1)), text)
    text = CAS.sub(lambda m: cas(f"9{batch:03d}{m.group(1)}-{m.group(2)}"), text)
    text = re.sub(r"^(@(?:Substance Name|Group Name|IUPAC Name):\s*)(.+)$", lambda m: f"{m.group(1)}{m.group(2)} {batch}",
                  text, flags=re.M)
    text = re.sub(r"^(@GMT Number:\s*GMT-)(\d+)", lambda m: f"{m.group(1)}{batch:03d}{m.group(2)}", text, flags=re.M)
    text = re.sub(r"^(@Group Number:\s*)(\d+)", lambda m: f"{m.group(1)}{batch:03d}{m.group(2)}", text, flags=re.M)
    text = re.sub(r"^(@Process Number:\s*)(\S+)", lambda m: f"{m.group(1)}{m.group(2)}-{batch:03d}", text, flags=re.M)
    return text


def clone_tree(src, dst, own_kind, batch):
    shutil.copytree(src, dst)
    for root, _, files in os.walk(dst):
        for f in files:
            if f.endswith((".xml", ".txt", ".properties")):
                path = os.path.join(root, f)
                with open(path, encoding="utf-8", errors="surrogateescape") as h:
                    content = h.read()
                with open(path, "w", encoding="utf-8", errors="surrogateescape") as h:
                    h.write(rewrite(content, own_kind, batch))


sources = [(name, DATA.match(name)) for name in sorted(os.listdir(DIR))]
sources = [(name, m) for name, m in sources if m]
count = 0
for name, m in sources:
    kind, nnn, memo, ext = m.groups()
    batches = range(1, (NS if kind in SUBSTANCE_BATCH_TYPES else NP) + 1)
    for b in batches:
        new = f"{kind}9{b:03d}{nnn}{memo}{ext}"
        src, dst = os.path.join(DIR, name), os.path.join(DIR, new)
        if ext == "-att":
            clone_tree(src, dst, kind, b)
        else:
            with open(src, encoding="utf-8") as h:
                content = h.read()
            with open(dst, "w", encoding="utf-8") as h:
                h.write(rewrite(content, kind, b))
            count += 1
print(f"{count} pages added ({len(sources)} data pages/dirs cloned, {NS} substance and {NP} process batches)")
