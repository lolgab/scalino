/** Never opened by lsp-trace-drive.py: the presentation compiler only reaches it through its
 *  source path, so `Counter()` in Main exercises constructor proxies of late-compiled classes. */
class Counter:
  private var n = 0
  def inc(): Int =
    n += 1
    n
