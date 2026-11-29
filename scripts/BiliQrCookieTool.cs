using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace ObsChuanDuo
{
    public class BiliQrCookieForm : Form
    {
        private const string USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

        private readonly PictureBox qrPictureBox;
        private readonly Label statusLabel;
        private readonly Button refreshButton;
        private readonly Timer pollTimer;
        private readonly JavaScriptSerializer jsonSerializer = new JavaScriptSerializer();

        private string currentQrKey = "";
        private bool isPolling = false;

        public BiliQrCookieForm()
        {
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;

            Text = "OBS船舵 — B 站扫码提取 Cookie";
            Size = new Size(400, 480);
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(24, 27, 36);
            ForeColor = Color.FromArgb(248, 250, 252);
            Font = new Font("Microsoft YaHei UI", 9.5f, FontStyle.Regular);

            Label titleLabel = new Label
            {
                Text = "手机 B 站扫码一键复制 Cookie",
                Font = new Font("Microsoft YaHei UI", 13f, FontStyle.Bold),
                ForeColor = Color.FromArgb(56, 189, 248),
                AutoSize = false,
                TextAlign = ContentAlignment.MiddleCenter,
                Bounds = new Rectangle(20, 18, 345, 30)
            };

            Label subLabel = new Label
            {
                Text = "打开哔哩哔哩 App 扫码并确认登录\n成功后自动复制 SESSDATA=...; buvid3=...; DedeUserID=...",
                Font = new Font("Microsoft YaHei UI", 8.5f, FontStyle.Regular),
                ForeColor = Color.FromArgb(148, 163, 184),
                AutoSize = false,
                TextAlign = ContentAlignment.MiddleCenter,
                Bounds = new Rectangle(20, 50, 345, 38)
            };

            Panel qrContainer = new Panel
            {
                BackColor = Color.White,
                Bounds = new Rectangle(82, 98, 220, 220)
            };

            qrPictureBox = new PictureBox
            {
                Bounds = new Rectangle(10, 10, 200, 200),
                SizeMode = PictureBoxSizeMode.Zoom,
                BackColor = Color.White
            };
            qrContainer.Controls.Add(qrPictureBox);

            statusLabel = new Label
            {
                Text = "正在加载二维码...",
                Font = new Font("Microsoft YaHei UI", 9.5f, FontStyle.Bold),
                ForeColor = Color.FromArgb(251, 191, 36),
                AutoSize = false,
                TextAlign = ContentAlignment.MiddleCenter,
                Bounds = new Rectangle(20, 330, 345, 44)
            };

            refreshButton = new Button
            {
                Text = "↻ 刷新二维码",
                Bounds = new Rectangle(127, 382, 130, 36),
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.FromArgb(36, 40, 54),
                ForeColor = Color.FromArgb(226, 232, 240),
                Cursor = Cursors.Hand
            };
            refreshButton.FlatAppearance.BorderColor = Color.FromArgb(71, 85, 105);
            refreshButton.Click += async (s, e) => await LoadNewQrCodeAsync();

            Controls.Add(titleLabel);
            Controls.Add(subLabel);
            Controls.Add(qrContainer);
            Controls.Add(statusLabel);
            Controls.Add(refreshButton);

            pollTimer = new Timer { Interval = 2000 };
            pollTimer.Tick += async (s, e) => await PollQrStatusAsync();

            Shown += async (s, e) => await LoadNewQrCodeAsync();
        }

        private async Task LoadNewQrCodeAsync()
        {
            pollTimer.Stop();
            currentQrKey = "";
            refreshButton.Enabled = false;
            statusLabel.ForeColor = Color.FromArgb(251, 191, 36);
            statusLabel.Text = "正在向 B 站申请登录二维码...";

            try
            {
                string json = await HttpGetAsync("https://passport.bilibili.com/x/passport-login/web/qrcode/generate", null);
                var root = jsonSerializer.Deserialize<Dictionary<string, object>>(json);
                var data = root != null && root.ContainsKey("data") ? root["data"] as Dictionary<string, object> : null;

                string qrUrl = data != null && data.ContainsKey("url") ? Convert.ToString(data["url"]) : "";
                string qrKey = data != null && data.ContainsKey("qrcode_key") ? Convert.ToString(data["qrcode_key"]) : "";

                if (string.IsNullOrEmpty(qrUrl) || string.IsNullOrEmpty(qrKey))
                {
                    statusLabel.ForeColor = Color.FromArgb(244, 63, 94);
                    statusLabel.Text = "获取二维码失败，请点击刷新重试";
                    refreshButton.Enabled = true;
                    return;
                }

                string imgApi = "https://api.qrserver.com/v1/create-qr-code/?size=200x200&data=" + Uri.EscapeDataString(qrUrl);
                byte[] imgBytes = await HttpGetBytesAsync(imgApi);
                using (MemoryStream ms = new MemoryStream(imgBytes))
                {
                    qrPictureBox.Image = Image.FromStream(ms);
                }

                currentQrKey = qrKey;
                statusLabel.ForeColor = Color.FromArgb(56, 189, 248);
                statusLabel.Text = "请使用手机哔哩哔哩 App 扫码登录";
                pollTimer.Start();
            }
            catch (Exception ex)
            {
                statusLabel.ForeColor = Color.FromArgb(244, 63, 94);
                statusLabel.Text = "网络异常：" + ex.Message;
            }
            finally
            {
                refreshButton.Enabled = true;
            }
        }

        private async Task PollQrStatusAsync()
        {
            if (isPolling || string.IsNullOrEmpty(currentQrKey))
                return;

            isPolling = true;
            try
            {
                CookieContainer cookieJar = new CookieContainer();
                string pollUrl = "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=" + Uri.EscapeDataString(currentQrKey);
                string json = await HttpGetAsync(pollUrl, cookieJar);

                var root = jsonSerializer.Deserialize<Dictionary<string, object>>(json);
                var data = root != null && root.ContainsKey("data") ? root["data"] as Dictionary<string, object> : null;
                if (data == null || !data.ContainsKey("code"))
                    return;

                int code = Convert.ToInt32(data["code"]);
                if (code == 86101)
                {
                    return;
                }
                if (code == 86090)
                {
                    statusLabel.ForeColor = Color.FromArgb(251, 191, 36);
                    statusLabel.Text = "✓ 已扫码！请在手机上点击「确认登录」...";
                    return;
                }
                if (code == 86038)
                {
                    pollTimer.Stop();
                    statusLabel.ForeColor = Color.FromArgb(244, 63, 94);
                    statusLabel.Text = "二维码已过期，请点击下方按钮刷新";
                    return;
                }
                if (code == 0)
                {
                    pollTimer.Stop();
                    statusLabel.ForeColor = Color.FromArgb(34, 197, 94);
                    statusLabel.Text = "登录成功！正在获取 buvid3 并复制...";

                    string crossUrl = data.ContainsKey("url") ? Convert.ToString(data["url"]) : "";
                    string sessdata = ExtractFromCookiesOrUrl(cookieJar, crossUrl, "SESSDATA");
                    string dedeUserId = ExtractFromCookiesOrUrl(cookieJar, crossUrl, "DedeUserID");
                    string buvid3 = await FetchBuvid3Async();

                    string formatted = string.Format("SESSDATA={0}; buvid3={1}; DedeUserID={2}", sessdata, buvid3, dedeUserId);
                    Clipboard.SetText(formatted);

                    statusLabel.ForeColor = Color.FromArgb(34, 197, 94);
                    statusLabel.Text = "✅ 已自动复制到剪贴板！可直接按 Ctrl+V 粘贴";

                    MessageBox.Show(
                        this,
                        "已成功生成并复制到系统剪贴板：\n\n" +
                        "格式：SESSDATA=...; buvid3=...; DedeUserID=" + dedeUserId + "\n\n" +
                        "现在可以直接到直播配置中按 Ctrl + V 粘贴。",
                        "复制成功",
                        MessageBoxButtons.OK,
                        MessageBoxIcon.Information
                    );
                }
            }
            catch
            {
                // Ignore transient poll errors
            }
            finally
            {
                isPolling = false;
            }
        }

        private static string ExtractFromCookiesOrUrl(CookieContainer jar, string url, string key)
        {
            if (jar != null)
            {
                foreach (Cookie c in jar.GetCookies(new Uri("https://bilibili.com")))
                {
                    if (string.Equals(c.Name, key, StringComparison.OrdinalIgnoreCase) && !string.IsNullOrEmpty(c.Value))
                        return c.Value;
                }
                foreach (Cookie c in jar.GetCookies(new Uri("https://passport.bilibili.com")))
                {
                    if (string.Equals(c.Name, key, StringComparison.OrdinalIgnoreCase) && !string.IsNullOrEmpty(c.Value))
                        return c.Value;
                }
            }
            if (!string.IsNullOrEmpty(url))
            {
                Match m = Regex.Match(url, "(?:[?&])" + Regex.Escape(key) + "=([^&]+)", RegexOptions.IgnoreCase);
                if (m.Success)
                    return m.Groups[1].Value;
            }
            return "";
        }

        private async Task<string> FetchBuvid3Async()
        {
            try
            {
                string json = await HttpGetAsync("https://api.bilibili.com/x/frontend/finger/spi", null);
                var root = jsonSerializer.Deserialize<Dictionary<string, object>>(json);
                var data = root != null && root.ContainsKey("data") ? root["data"] as Dictionary<string, object> : null;
                string b3 = data != null && data.ContainsKey("b_3") ? Convert.ToString(data["b_3"]) : "";
                return string.IsNullOrEmpty(b3) ? "" : b3;
            }
            catch
            {
                return "";
            }
        }

        private static async Task<string> HttpGetAsync(string url, CookieContainer jar)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = "GET";
            req.UserAgent = USER_AGENT;
            req.Referer = "https://www.bilibili.com/";
            req.Timeout = 8000;
            if (jar != null)
                req.CookieContainer = jar;

            using (WebResponse resp = await req.GetResponseAsync())
            using (Stream s = resp.GetResponseStream())
            using (StreamReader sr = new StreamReader(s, Encoding.UTF8))
            {
                return await sr.ReadToEndAsync();
            }
        }

        private static async Task<byte[]> HttpGetBytesAsync(string url)
        {
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = "GET";
            req.UserAgent = USER_AGENT;
            req.Timeout = 8000;
            using (WebResponse resp = await req.GetResponseAsync())
            using (Stream s = resp.GetResponseStream())
            using (MemoryStream ms = new MemoryStream())
            {
                await s.CopyToAsync(ms);
                return ms.ToArray();
            }
        }

        [STAThread]
        public static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new BiliQrCookieForm());
        }
    }
}
