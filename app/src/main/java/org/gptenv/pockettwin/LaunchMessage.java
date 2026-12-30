package org.gptenv.pockettwin;

/** Never echo or persist Termux's error bundle, command, stdin or traceback. */
final class LaunchMessage {
    static String describe(String output,String detail,int error,int exit) {
        String status = output.trim();
        if (status.equals("PT_BUSY"))
            return "A Pocket Twin runtime already has the disks open. Tap Reconnect in the app that started it. Don’t delete the lock or disk files.";
        if (status.equals("PT_BIND"))
            return "The local console port is busy. Close the conflicting process, then start the VM again.";
        if (status.startsWith("PT_ERROR ") && status.length() <= 229 && !status.contains("\n"))
            return status.substring(9);
        if (detail.contains("allow-external-apps"))
            return "Termux blocked the request. Check allow-external-apps in ~/.termux/termux.properties and run termux-reload-settings.";
        if (error != 0 && detail.contains("/bin/python"))
            return "Termux could not launch Python. Run pkg install python in Termux.";
        if (error != 0) return "Termux rejected the launch (error " + error + "). Check the Termux notification and command permission.";
        if (exit != 0) return "The Termux runtime exited with code " + exit + ". Check ~/.pocket-twin/latest.log.";
        return null;
    }
}
