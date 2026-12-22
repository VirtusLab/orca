"""A tiny to-do list kept in todo.json."""
import json
import sys

PATH = "todo.json"


def load():
    try:
        with open(PATH) as f:
            return json.load(f)
    except FileNotFoundError:
        return []


def save(items):
    with open(PATH, "w") as f:
        json.dump(items, f)


def add(text):
    items = load()
    items.append({"text": text, "done": False})
    save(items)


def list_items():
    for i, item in enumerate(load()):
        mark = "x" if item["done"] else " "
        print(f"{i} [{mark}] {item['text']}")


def main(argv):
    cmd = argv[1]
    if cmd == "add":
        add(" ".join(argv[2:]))
    elif cmd == "list":
        list_items()


if __name__ == "__main__":
    main(sys.argv)
