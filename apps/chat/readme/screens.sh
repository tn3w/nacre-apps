storage=data
screens=(Chats Thread Connect Settings)
settle=3

stage() {
    adb shell am broadcast -n "$package/.Demo" >/dev/null
    sleep 3
}
