// Salt Reactor - visualisation settings shared with the SPW plugin.
// SPDX-License-Identifier: MIT
//
// The plugin's config file (reactor.json) is the single source of truth. Before
// spawning the helper it also writes settings.json, which this class reads at
// startup so the window never flashes with a stale mode.
using System;
using System.Collections.Generic;
using System.IO;
using System.Text;

namespace SaltReactor
{
    internal sealed class ReactorSettings
    {
        public const double DefaultGain = 1.4;
        public const double DefaultSmoothing = 0.75;
        public const int DefaultFps = 60;

        public double Gain = DefaultGain;
        public double Smoothing = DefaultSmoothing;
        public bool Bloom = true;
        public int Fps = DefaultFps;
        public bool AlwaysOnTop;
        public bool Fullscreen;
        public string AudioSource = "process";

        public bool SystemLoopback
        {
            get { return string.Equals(AudioSource, "system", StringComparison.OrdinalIgnoreCase); }
        }

        public static ReactorSettings Load(string path)
        {
            if (string.IsNullOrEmpty(path)) return new ReactorSettings();
            try
            {
                if (!File.Exists(path)) return new ReactorSettings();
                return FromMap(Json.ParseObject(File.ReadAllText(path, Encoding.UTF8)));
            }
            catch
            {
                return new ReactorSettings();
            }
        }

        public static ReactorSettings FromMap(Dictionary<string, object> map)
        {
            var settings = new ReactorSettings();
            settings.Gain = Clamp(Json.Double(map, "gain", DefaultGain), 0.1, 8.0);
            settings.Smoothing = Clamp(Json.Double(map, "smoothing", DefaultSmoothing), 0.0, 0.95);
            settings.Bloom = Json.Bool(map, "bloom", true);
            settings.Fps = Clamp(Json.Int(map, "fps", DefaultFps), 15, 240);
            settings.AlwaysOnTop = Json.Bool(map, "alwaysOnTop", false);
            settings.Fullscreen = Json.Bool(map, "fullscreen", false);
            string source = Json.String(map, "audioSource", "process");
            settings.AudioSource = string.Equals(source, "system", StringComparison.OrdinalIgnoreCase)
                ? "system" : "process";
            return settings;
        }

        public Dictionary<string, object> ToMap()
        {
            var map = new Dictionary<string, object>();
            map["gain"] = Gain;
            map["smoothing"] = Smoothing;
            map["bloom"] = Bloom;
            map["fps"] = Fps;
            map["alwaysOnTop"] = AlwaysOnTop;
            map["fullscreen"] = Fullscreen;
            map["audioSource"] = AudioSource;
            return map;
        }

        public string ToJson()
        {
            return "{\"gain\":" + Gain.ToString("0.###") +
                   ",\"smoothing\":" + Smoothing.ToString("0.###") +
                   ",\"bloom\":" + (Bloom ? "true" : "false") +
                   ",\"fps\":" + Fps +
                   ",\"alwaysOnTop\":" + (AlwaysOnTop ? "true" : "false") +
                   ",\"fullscreen\":" + (Fullscreen ? "true" : "false") +
                   ",\"audioSource\":\"" + AudioSource + "\"}";
        }

        private static double Clamp(double value, double min, double max)
        {
            if (value < min) return min;
            if (value > max) return max;
            return value;
        }

        private static int Clamp(int value, int min, int max)
        {
            if (value < min) return min;
            if (value > max) return max;
            return value;
        }
    }
}
