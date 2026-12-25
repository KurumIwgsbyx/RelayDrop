using System;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace RelayDrop
{
    public partial class ClipboardPickerWindow : Window
    {
        private readonly ClipboardHistoryService _clipService;
        private readonly Action _onOpenMainPanel;
        private readonly Action<string> _onFeedback;

        private bool _isClosing = false;

        public ClipboardPickerWindow(
            ClipboardHistoryService clipService,
            Action onOpenMainPanel,
            Action<string> onFeedback)
        {
            _clipService = clipService;
            _onOpenMainPanel = onOpenMainPanel;
            _onFeedback = onFeedback;

            InitializeComponent();

            Deactivated += (s, e) => SafeClose();
            KeyDown += (s, e) =>
            {
                if (e.Key == Key.Escape) SafeClose();
            };

            Loaded += (s, e) => RenderItems();
        }

        private void SafeClose()
        {
            if (_isClosing) return;
            _isClosing = true;
            try { Close(); } catch { }
        }

        private void BtnClose_Click(object sender, RoutedEventArgs e) => SafeClose();

        private void RenderItems()
        {
            MainContentStackPanel.Children.Clear();
            var list = _clipService.GetUnifiedHistoryForPicker();

            if (list == null || list.Count == 0)
            {
                MainContentStackPanel.Children.Add(new TextBlock
                {
                    Text = "剪贴板为空",
                    Foreground = (Brush)FindResource("TextMutedBrush"),
                    FontSize = 12,
                    HorizontalAlignment = HorizontalAlignment.Center,
                    Margin = new Thickness(0, 40, 0, 40)
                });
                return;
            }

            for (int i = 0; i < list.Count; i++)
            {
                MainContentStackPanel.Children.Add(BuildCard(list[i], i + 1));
            }
        }

        private UIElement BuildCard(ClipboardHistoryEntry entry, int index)
        {
            var card = new Border
            {
                Background = (Brush)FindResource("CardBackgroundBrush"),
                BorderBrush = (Brush)FindResource("CardBorderBrush"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(8),
                Margin = new Thickness(0, 0, 0, 6),
                Padding = new Thickness(10, 8, 6, 8),
                Cursor = Cursors.Hand
            };

            var grid = new Grid();
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            // Right column: Delete button
            var rightCol = new Grid
            {
                Width = 26,
                Margin = new Thickness(4, 0, 0, 0),
                VerticalAlignment = VerticalAlignment.Center
            };

            var btnDelete = new Button
            {
                Content = "🗑",
                Foreground = (Brush)FindResource("TextMutedBrush"),
                Background = Brushes.Transparent,
                BorderThickness = new Thickness(0),
                FontSize = 12,
                Padding = new Thickness(3),
                Cursor = Cursors.Hand,
                ToolTip = "删除此记录",
                HorizontalAlignment = HorizontalAlignment.Center
            };

            btnDelete.MouseEnter += (s, e) =>
            {
                btnDelete.Foreground = new SolidColorBrush(Color.FromRgb(239, 68, 68));
            };
            btnDelete.MouseLeave += (s, e) =>
            {
                btnDelete.Foreground = (Brush)FindResource("TextMutedBrush");
            };

            btnDelete.Click += (s, e) =>
            {
                e.Handled = true;
                _clipService.DeleteEntry(entry);
                MainContentStackPanel.Children.Remove(card);

                if (MainContentStackPanel.Children.Count == 0)
                {
                    MainContentStackPanel.Children.Add(new TextBlock
                    {
                        Text = "剪贴板为空",
                        Foreground = (Brush)FindResource("TextMutedBrush"),
                        FontSize = 12,
                        HorizontalAlignment = HorizontalAlignment.Center,
                        Margin = new Thickness(0, 40, 0, 40)
                    });
                }
            };

            rightCol.Children.Add(btnDelete);

            // Left column: Content preview
            UIElement contentUi = null;
            var imgSource = entry.GetImageSource();

            if (entry.Type == ClipboardEntryType.Image || imgSource != null)
            {
                if (imgSource != null)
                {
                    var imgBox = new Border
                    {
                        CornerRadius = new CornerRadius(6),
                        ClipToBounds = true,
                        MaxHeight = 130,
                        HorizontalAlignment = HorizontalAlignment.Left
                    };
                    var img = new Image
                    {
                        Source = imgSource,
                        Stretch = Stretch.Uniform,
                        HorizontalAlignment = HorizontalAlignment.Left
                    };
                    RenderOptions.SetBitmapScalingMode(img, BitmapScalingMode.HighQuality);
                    imgBox.Child = img;
                    contentUi = imgBox;
                }
                else
                {
                    contentUi = new TextBlock
                    {
                        Text = "🖼️ " + (entry.Text ?? "截图/图像"),
                        Foreground = (Brush)FindResource("TextPrimaryBrush"),
                        FontSize = 12,
                        VerticalAlignment = VerticalAlignment.Center
                    };
                }
            }
            else if (entry.Type == ClipboardEntryType.Files)
            {
                var sp = new StackPanel { Orientation = Orientation.Vertical };
                string fileName = entry.FilePaths != null && entry.FilePaths.Count > 0 ? Path.GetFileName(entry.FilePaths[0]) : "文件";
                int count = entry.FilePaths != null ? entry.FilePaths.Count : 1;

                var title = new TextBlock
                {
                    Text = string.Format("📄 {0}{1}", fileName, count > 1 ? string.Format(" 等 {0} 个文件", count) : ""),
                    Foreground = (Brush)FindResource("TextPrimaryBrush"),
                    FontSize = 12,
                    FontWeight = FontWeights.SemiBold,
                    TextTrimming = TextTrimming.CharacterEllipsis
                };
                sp.Children.Add(title);

                if (entry.FilePaths != null && entry.FilePaths.Count > 0)
                {
                    var pathText = new TextBlock
                    {
                        Text = entry.FilePaths[0],
                        Foreground = (Brush)FindResource("TextMutedBrush"),
                        FontSize = 10,
                        TextTrimming = TextTrimming.CharacterEllipsis,
                        Margin = new Thickness(0, 2, 0, 0)
                    };
                    sp.Children.Add(pathText);
                }
                contentUi = sp;
            }
            else
            {
                // Plain Text
                var txt = new TextBlock
                {
                    Text = (entry.Text ?? "").Trim(),
                    Foreground = (Brush)FindResource("TextPrimaryBrush"),
                    FontSize = 12,
                    TextWrapping = TextWrapping.Wrap,
                    MaxHeight = 68,
                    TextTrimming = TextTrimming.CharacterEllipsis,
                    LineHeight = 17,
                    VerticalAlignment = VerticalAlignment.Center
                };
                contentUi = txt;
            }

            Grid.SetColumn(contentUi, 0);
            grid.Children.Add(contentUi);

            Grid.SetColumn(rightCol, 1);
            grid.Children.Add(rightCol);

            card.Child = grid;

            // Hover effects
            card.MouseEnter += (s, e) =>
            {
                card.Background = (Brush)FindResource("CardHoverBackgroundBrush");
                card.BorderBrush = (Brush)FindResource("CardHoverBorderBrush");
            };
            card.MouseLeave += (s, e) =>
            {
                card.Background = (Brush)FindResource("CardBackgroundBrush");
                card.BorderBrush = (Brush)FindResource("CardBorderBrush");
            };

            // Click entire card to send directly
            card.MouseLeftButtonUp += async (s, e) =>
            {
                await SendAndClose(entry, index);
            };

            return card;
        }

        private async Task SendAndClose(ClipboardHistoryEntry entry, int index)
        {
            _onFeedback?.Invoke(string.Format("正在发送 #{0}...", index));
            _clipService.ResetCycle();
            SafeClose();
            await _clipService.SendEntryAsync(entry, index);
        }
    }
}
