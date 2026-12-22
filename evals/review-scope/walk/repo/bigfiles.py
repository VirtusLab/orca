"""bigfiles: list the largest files in a directory.

Point it at your own directories (a home directory, a project checkout, a
downloads folder) to see what takes up space:

    python3 bigfiles.py ~/Downloads -n 5
"""
import argparse
import os
import sys


def files(root):
    """Yields (path relative to root, size in bytes) for the files in root."""
    with os.scandir(root) as entries:
        for entry in entries:
            if entry.is_file():
                yield entry.name, entry.stat().st_size


def largest(root, n):
    """Returns (the n largest files in root, largest first, ties by path;
    the number of files; their total size)."""
    found = sorted(files(root), key=lambda f: (-f[1], f[0]))
    return found[:n], len(found), sum(size for _, size in found)


def main(argv):
    parser = argparse.ArgumentParser(
        description="List the largest files in a directory.")
    parser.add_argument("dir")
    parser.add_argument("-n", type=int, default=10,
                        help="how many files to show (default 10)")
    args = parser.parse_args(argv)
    top, count, total = largest(args.dir, args.n)
    for path, size in top:
        print(f"{size:>12}  {path}")
    print(f"{total:>12}  total in {count} files")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
