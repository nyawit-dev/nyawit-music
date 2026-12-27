#!/bin/sh

APPDIR="${APPDIR:-$(dirname "$(readlink -f "$0")")}"
export APPDIR
# Fewer glibc arenas keep the JVM's native heap from growing with thread count.
export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-2}"
export MALLOC_MMAP_THRESHOLD_="${MALLOC_MMAP_THRESHOLD_:-131072}"

# Entries the user or another tool created stay alone.
is_own_entry() {
    [ -f "$1" ] && grep -Eqx 'X-(Metrolist|NyawitMusic)-AppImage=true' "$1"
}

install_desktop_entry() {
    # AppImage managers (such as Gear Lever) signal that integration is already handled.
    [ -z "${DESKTOPINTEGRATION:-}" ] || return 0
    # Package managers install their own desktop entries.
    [ -n "${APPIMAGE:-}" ] || return 0
    case "$APPIMAGE" in /*) ;; *) return 0 ;; esac
    case "${XDG_DATA_HOME:-}" in
        /*) data_home="$XDG_DATA_HOME" ;;
        *) data_home="$HOME/.local/share" ;;
    esac
    # Prefer the stable desktop file, then the nightly one, then any other entry.
    source="$APPDIR/com.metrolist.desktop.desktop"
    if [ ! -f "$source" ]; then
        for candidate in "$APPDIR"/com.metrolist.desktop.*.desktop "$APPDIR"/*.desktop; do
            if [ -f "$candidate" ]; then source="$candidate"; break; fi
        done
    fi
    app_id="$(basename "$source" .desktop)"
    # A user entry of the old package wins: leave everything alone.
    legacy="$data_home/applications/Metrolist.desktop"
    if [ -f "$legacy" ] && ! is_own_entry "$legacy"; then
        return 0
    fi
    # A system package entry wins over the AppImage.
    old_ifs="$IFS"
    IFS=:
    for directory in ${XDG_DATA_DIRS:-/usr/local/share:/usr/share}; do
        [ "${directory%/}" != "${data_home%/}" ] || continue
        if [ -f "$directory/applications/NyawitMusic.desktop" ] || [ -f "$directory/applications/$app_id.desktop" ]; then
            IFS="$old_ifs"
            return 0
        fi
    done
    IFS="$old_ifs"
    cr="$(printf '\r')"
    case "$APPIMAGE$data_home" in
        *'
'*|*"$cr"*) return 1 ;;
    esac
    icon="$data_home/icons/hicolor/512x512/apps/NyawitMusic.png"
    mkdir -p "$data_home/applications" "$(dirname "$icon")" || return 1
    cp "$APPDIR/NyawitMusic.png" "$icon" || return 1
    # Desktop entries unescape strings before parsing quoted Exec arguments.
    launcher="$(printf '%s' "$APPIMAGE" | sed -e 's/\\/\\\\\\\\/g' -e 's/["`$]/\\\\&/g' -e 's/%/%%/g')"
    icon="$(printf '%s' "$icon" | sed 's/\\/\\\\/g')"
    marker='X-Metrolist-AppImage=true'
    [ "$app_id" = com.metrolist.desktop ] || marker='X-NyawitMusic-AppImage=true'
    # Install the canonical entry plus the NyawitMusic alias used by the fork.
    for target in "$data_home/applications/$app_id.desktop" "$data_home/applications/NyawitMusic.desktop"; do
        if [ -f "$target" ] && ! grep -Eqx 'X-(Metrolist|NyawitMusic)-AppImage=true' "$target"; then
            continue
        fi
        entry="$(mktemp "$data_home/applications/.NyawitMusic.XXXXXX")" || return 1
        if ! {
                while IFS= read -r line || [ -n "$line" ]; do
                    case "$line" in
                        Exec=*) printf 'Exec=env "%s" %%u\n' "$launcher" ;;
                        Icon=*) printf 'Icon=%s\n' "$icon" ;;
                        *) printf '%s\n' "$line" ;;
                    esac
                done < "$source" > "$entry" && printf '%s\n' "$marker" >> "$entry"
            } || ! chmod 644 "$entry" || ! mv -f "$entry" "$target"; then
            rm -f "$entry"
            return 1
        fi
    done
    # Remove the legacy Metrolist entry when the AppImage is stable, or when it starts the same launcher; nightly stays.
    if is_own_entry "$legacy" && {
            [ "$app_id" = com.metrolist.desktop ] || [ "$app_id" = NyawitMusic ] ||
            grep -qxF "Exec=env \"$launcher\" %u" "$legacy"
        }; then
        rm -f "$legacy"
    fi
}

install_desktop_entry || printf '%s\n' 'NyawitMusic could not install its AppImage desktop entry' >&2
exec "$APPDIR/bin/NyawitMusic" "$@"
