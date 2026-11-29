storage=data
screens=(Chats NewChat Connect Settings)
settle=3

stage() {
    adb shell am start -W -n "$package/.MainActivity" >/dev/null
    sleep 5
}
