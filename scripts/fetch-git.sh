#!/usr/bin/env bash

# Downloads Termux's latest arm64 git and the libraries it links, and lays them out for the APK:
#   <jniLibs dir>/arm64-v8a/lib*.so  executables and libraries, named so the APK extracts them to nativeLibraryDir
#   <assets dir>/git/links           "<path> <packaged name>" per symlink the app makes into nativeLibraryDir:
#                                    exec/<name> for git and its helpers, lib/<soname> for a soname that is not lib*.so
#   <assets dir>/git/packages        "<package> <version>" per Termux package used, for the GPL source offer
#   <assets dir>/git/licenses/<package>  the package's license text, as Termux ships it
# Termux builds against bionic with 16 KB page alignment, which is what Play requires of every bundled ELF.
# Usage: scripts/fetch-git.sh <jniLibs dir> <assets dir>
# Bash 3 compatible, since macOS ships no newer one.

set -euo pipefail

LIBS=$1/arm64-v8a
ASSETS=$2/git
REPO=https://packages.termux.dev/apt/termux-main
# git's Depends that the binaries we ship never load: less is the pager, libexpat only serves http-push
SKIP_PACKAGES=" less ncurses libexpat ca-certificates resolv-conf "
SKIP_LIBS=" libpcre2-16.so libpcre2-32.so libpcre2-posix.so libcharset.so "

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
rm -rf "$LIBS" "$ASSETS"
mkdir -p "$LIBS" "$ASSETS"

curl -fsSL "$REPO/dists/stable/main/binary-aarch64/Packages" -o "$WORK/Packages"

# Prints "<package> <version>" for every entry in the index
ENTRIES='{ p = v = ""; n = split($0, l, "\n"); for (i = 1; i <= n; i++) { if (l[i] ~ /^Package: /) p = substr(l[i], 10); if (l[i] ~ /^Version: /) v = substr(l[i], 10) } }'

# A package's newest entry: the index can list one twice while Termux replaces it, and apt takes the newest too
stanza() {
  VERSION=$(awk -v RS= -v pkg="$1" "$ENTRIES"' p == pkg { print v }' "$WORK/Packages" | sort -V | tail -1)
  awk -v RS= -v pkg="$1" -v ver="$VERSION" "$ENTRIES"' p == pkg && v == ver { print; exit }' "$WORK/Packages"
}

field() {
  stanza "$1" | sed -n "s/^$2: //p"
}

SEEN=" "
visit() {
  case "$SEEN$SKIP_PACKAGES" in *" $1 "*) return ;; esac
  SEEN="$SEEN$1 "

  if [ -z "$(field "$1" Version)" ]; then
    echo "Termux has no package $1" >&2
    exit 1
  fi

  for DEP in $(field "$1" Depends | tr ',' '\n' | sed 's/(.*)//; s/|.*//' | tr -d ' '); do
    visit "$DEP"
  done
}
visit git

ROOT=$WORK/root
mkdir -p "$ROOT"
unpack() {
  curl -fsSL "$REPO/$(field "$1" Filename)" -o "$WORK/$1.deb"
  echo "$(field "$1" SHA256)  $WORK/$1.deb" | shasum -a 256 -c - > /dev/null

  # dpkg-deb on Linux; on macOS bsdtar reads the .deb, which macOS's own ar cannot
  if command -v dpkg-deb > /dev/null; then
    dpkg-deb -x "$WORK/$1.deb" "$ROOT"
  else
    tar -xOf "$WORK/$1.deb" 'data.tar.*' | tar -xf - -C "$ROOT"
  fi
}
for PKG in $SEEN; do
  unpack "$PKG"
  echo "$PKG $(field "$PKG" Version)" >> "$ASSETS/packages"
done
# Holds the common license texts that packages' copyright files link to; it ships no code
unpack termux-licenses
sort -o "$ASSETS/packages" "$ASSETS/packages"

PREFIX=$ROOT/data/data/com.termux/files/usr

mkdir -p "$ASSETS/licenses"
for PKG in $SEEN; do
  # Termux names a license file copyright, or leaves it under the project's own name, COPYING
  FILES=("$PREFIX/share/doc/$PKG"/copyright*)
  [ -f "${FILES[0]}" ] || FILES=("$PREFIX/share/doc/$PKG"/COPYING*)

  # A package under several licenses ships one file each, which a rule keeps apart
  for FILE in "${FILES[@]}"; do
    if [ ! -f "$FILE" ]; then
      echo "Termux package $PKG ships no license file" >&2
      exit 1
    fi
    [ -s "$ASSETS/licenses/$PKG" ] && printf '\n%s\n\n' "------------------------------------------------------------------------" >> "$ASSETS/licenses/$PKG"
    cat "$FILE" >> "$ASSETS/licenses/$PKG"
  done
done

cp "$PREFIX/bin/git" "$LIBS/libgit.so"
cp "$PREFIX/libexec/git-core/git-remote-http" "$LIBS/libgit-remote-http.so"
cat > "$ASSETS/links" <<EOF
exec/git libgit.so
exec/git-upload-pack libgit.so
exec/git-receive-pack libgit.so
exec/git-remote-http libgit-remote-http.so
exec/git-remote-https libgit-remote-http.so
EOF

# git runs some commands through its compiled-in shell, Termux's sh. Pointing it at Android's own, padded with slashes
# to the same length, leaves every other string in the binary where it was.
for EXE in "$LIBS/libgit.so" "$LIBS/libgit-remote-http.so"; do
  perl -0777 -pi -e 's{/data/data/com\.termux/files/usr(/bin/sh\0)}{"/" x 25 . "system$1"}ge' "$EXE"
  if ! grep -q '//system/bin/sh' "$EXE"; then
    echo "Found no shell path to patch in $EXE" >&2
    exit 1
  fi
done

# A versioned soname such as libssl.so.3 ships as libssl.so and is linked back to its soname
for LIB in "$PREFIX"/lib/lib*.so "$PREFIX"/lib/lib*.so.[0-9] "$PREFIX"/lib/lib*.so.[0-9][0-9]; do
  [ -e "$LIB" ] || continue
  [ -L "$LIB" ] && [ "${LIB%.so}" != "$LIB" ] && continue
  NAME=$(basename "$LIB")
  PACKAGED=${NAME%%.so*}.so
  case "$SKIP_LIBS" in *" $PACKAGED "*) continue ;; esac

  cp -L "$LIB" "$LIBS/$PACKAGED"
  if [ "$NAME" != "$PACKAGED" ]; then
    echo "lib/$NAME $PACKAGED" >> "$ASSETS/links"
  fi
done

echo "Fetched $(wc -l < "$ASSETS/packages" | tr -d ' ') Termux packages, $(ls "$LIBS" | wc -l | tr -d ' ') files into $LIBS"
