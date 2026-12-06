#!/bin/bash
# Prints the phone's temperatures once: chip (AP), skin, battery, thermal status
# (0 = no throttling), charging, battery level. The benchmark starts runs below AP 35 °C, status 0.
ADB="${ADB:-$HOME/Android/Sdk/platform-tools/adb}"
report=$("$ADB" shell dumpsys thermalservice 2>/dev/null)
thermal=$(echo "$report" | sed -n '/Current temperatures from HAL/,/Current cooling devices/p')
status=$(echo "$report" | grep -m1 -o 'Thermal Status: [0-9]*' | grep -o '[0-9]*$')
battery=$("$ADB" shell dumpsys battery 2>/dev/null)
temp() { echo "$thermal" | grep -o "mValue=[0-9.]*, mType=[0-9]*, mName=$1," | grep -o 'mValue=[0-9.]*' | cut -d= -f2; }
charging=$(echo "$battery" | grep -qE '(AC|USB|Wireless) powered: true' && echo yes || echo no)
level=$(echo "$battery" | grep -m1 -o 'level: [0-9]*' | grep -o '[0-9]*$')
if [ -z "$status" ]; then
    echo "$(date +%H:%M:%S)  phone not connected"
else
    echo "$(date +%H:%M:%S)  chip $(temp AP) °C  skin $(temp SKIN) °C  battery $(temp BAT) °C  status $status  charging $charging  $level%"
fi
