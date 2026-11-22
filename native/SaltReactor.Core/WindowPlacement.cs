// Salt Reactor - window placement persistence.
// SPDX-License-Identifier: MIT
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Globalization;
using System.IO;
using System.Text;
using System.Windows.Forms;

namespace SaltReactor
{
    internal sealed class WindowPlacement
    {
        public Rectangle Bounds = Rectangle.Empty;
        public bool Maximized;

        public static string DefaultPath()
        {
            string root = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            if (string.IsNullOrEmpty(root)) root = Path.GetTempPath();
            return Path.Combine(root, "SaltReact", "window.json");
        }

        public static WindowPlacement Load(string path)
        {
            var placement = new WindowPlacement();
            try
            {
                if (!File.Exists(path)) return placement;
                var map = Json.ParseObject(File.ReadAllText(path, Encoding.UTF8));
                int x = Json.Int(map, "x", int.MinValue);
                int y = Json.Int(map, "y", int.MinValue);
                int w = Json.Int(map, "w", 0);
                int h = Json.Int(map, "h", 0);
                if (x != int.MinValue && y != int.MinValue && w > 320 && h > 200)
                {
                    var bounds = new Rectangle(x, y, w, h);
                    if (IsVisibleOnAnyScreen(bounds)) placement.Bounds = bounds;
                }
                placement.Maximized = Json.Bool(map, "maximized", false);
            }
            catch
            {
                // A corrupt placement file must never stop the window from opening.
            }
            return placement;
        }

        public void Save(string path)
        {
            try
            {
                string directory = Path.GetDirectoryName(path);
                if (!string.IsNullOrEmpty(directory)) Directory.CreateDirectory(directory);
                var map = new Dictionary<string, object>();
                map["x"] = Bounds.X;
                map["y"] = Bounds.Y;
                map["w"] = Bounds.Width;
                map["h"] = Bounds.Height;
                map["maximized"] = Maximized;
                File.WriteAllText(path, new System.Web.Script.Serialization.JavaScriptSerializer().Serialize(map),
                    new UTF8Encoding(false));
            }
            catch
            {
            }
        }

        public static bool IsVisibleOnAnyScreen(Rectangle bounds)
        {
            foreach (Screen screen in Screen.AllScreens)
            {
                if (screen.WorkingArea.IntersectsWith(bounds)) return true;
            }
            return false;
        }

        public static Rectangle FitToScreen(Rectangle bounds)
        {
            if (bounds.IsEmpty) return bounds;
            Screen best = null;
            int bestArea = 0;
            foreach (Screen screen in Screen.AllScreens)
            {
                Rectangle intersect = Rectangle.Intersect(screen.WorkingArea, bounds);
                int area = intersect.Width * intersect.Height;
                if (area > bestArea) { bestArea = area; best = screen; }
            }
            if (best == null) return bounds;
            Rectangle work = best.WorkingArea;
            int width = Math.Min(bounds.Width, work.Width);
            int height = Math.Min(bounds.Height, work.Height);
            int x = Math.Max(work.X, Math.Min(bounds.X, work.Right - width));
            int y = Math.Max(work.Y, Math.Min(bounds.Y, work.Bottom - height));
            return new Rectangle(x, y, width, height);
        }

        public static string FormatShort(Rectangle bounds)
        {
            return bounds.Width.ToString(CultureInfo.InvariantCulture) + "x" +
                   bounds.Height.ToString(CultureInfo.InvariantCulture) + " at " +
                   bounds.X.ToString(CultureInfo.InvariantCulture) + "," +
                   bounds.Y.ToString(CultureInfo.InvariantCulture);
        }
    }
}
