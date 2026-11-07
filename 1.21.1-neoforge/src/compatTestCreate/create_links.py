"""Writes resources/data/skein_speedee_test/structure/create_links.nbt.

Four Create redstone links in a row, for the -PcreateWorldgenTest run: each
link's block entity looks up its two frequencies as world generation loads it.
One frequency item carries a component, so the lookup that builds a new
frequency is reached as well as the one that interns a plain item.
Python 3 standard library only: python3 -I create_links.py
"""
import gzip
import pathlib
import struct


def string(value):
    data = value.encode("utf-8")
    return struct.pack(">H", len(data)) + data


def payload(tag, value):
    if tag == 3:
        return struct.pack(">i", value)
    if tag == 8:
        return string(value)
    if tag == 9:
        kind, items = value
        return bytes([kind]) + struct.pack(">i", len(items)) + b"".join(payload(kind, item) for item in items)
    if tag == 10:
        return b"".join(bytes([t]) + string(name) + payload(t, v) for name, (t, v) in value.items()) + b"\0"
    raise ValueError(tag)


def compound(**fields):
    return 10, fields


def text(value):
    return 8, value


def integer(value):
    return 3, value


def item(name, **components):
    fields = {"id": text(name), "count": integer(1)}
    if components:
        fields["components"] = compound(**{k: text(v) for k, v in components.items()})
    return compound(**fields)


FREQUENCIES = [
    (item("minecraft:stone"), item("minecraft:dirt")),
    (item("minecraft:stone"), item("minecraft:stone")),
    (item("minecraft:oak_planks"), item("minecraft:paper", **{"minecraft:custom_name": '"skein"'})),
    (compound(), compound()),
]

blocks = []
for i, (first, last) in enumerate(FREQUENCIES):
    nbt = compound(id=text("create:redstone_link"), FrequencyFirst=first, FrequencyLast=last)
    blocks.append(compound(state=integer(0), pos=(9, (3, [i * 2, 0, 0])), nbt=nbt)[1])

root = {
    "DataVersion": integer(3955),
    "size": (9, (3, [len(FREQUENCIES) * 2 - 1, 1, 1])),
    "palette": (9, (10, [{
        "Name": text("create:redstone_link"),
        "Properties": compound(facing=text("up"), powered=text("false"), receiver=text("false")),
    }])),
    "blocks": (9, (10, blocks)),
    "entities": (9, (10, [])),
}

out = pathlib.Path(__file__).parent / "resources/data/skein_speedee_test/structure/create_links.nbt"
out.write_bytes(gzip.compress(b"\x0a" + string("") + payload(10, root), mtime=0))
print(out)
