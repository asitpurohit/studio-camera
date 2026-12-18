#!/bin/zsh
git add -A
git commit -m "Add Studio Camera files and APK workflow" || true
git remote remove origin 2>/dev/null || true
git remote add origin https://github.com/asitpurohit/studio-camera.git
git push -u origin main
