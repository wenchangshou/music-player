const { execFileSync } = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");

function build() {
  const cwd = path.join(__dirname, "..");
  fs.mkdirSync(path.join(cwd, "dist"), { recursive: true });
  execFileSync("clang++", [
    "-std=c++17", "-O2", "-fobjc-arc", "-mmacosx-version-min=12.0",
    "-arch", "arm64", "-arch", "x86_64", "mac-usb.mm",
    "-framework", "AppKit", "-framework", "MediaPlayer", "-framework", "Foundation", "-framework", "CoreAudio", "-framework", "AudioToolbox",
    "-o", "dist/lr-usb",
  ], { cwd, stdio: "inherit" });
  execFileSync("codesign", ["--force", "--sign", "-", "dist/lr-usb"], { cwd });
}
module.exports = async ({ electronPlatformName }) => {
  if (electronPlatformName === "darwin") build();
};
if (require.main === module && process.platform === "darwin") build();
