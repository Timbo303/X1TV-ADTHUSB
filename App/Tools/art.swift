// Renders the launcher banner (320x180) and icon (96x96) for xhdpi.
// Usage: swift art.swift <res dir>
import AppKit

func render(_ w: Int, _ h: Int, to path: String, draw: (CGContext) -> Void) {
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: w, pixelsHigh: h, bitsPerSample: 8,
                               samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                               colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.saveGraphicsState()
    let g = NSGraphicsContext(bitmapImageRep: rep)!
    NSGraphicsContext.current = g
    draw(g.cgContext)
    NSGraphicsContext.restoreGraphicsState()
    try! rep.representation(using: .png, properties: [:])!.write(to: URL(fileURLWithPath: path))
}

func background(_ c: CGContext, _ rect: CGRect, radius: CGFloat) {
    let path = CGPath(roundedRect: rect, cornerWidth: radius, cornerHeight: radius, transform: nil)
    c.addPath(path)
    c.clip()
    let colors = [NSColor(srgbRed: 0.05, green: 0.07, blue: 0.11, alpha: 1).cgColor,
                  NSColor(srgbRed: 0.08, green: 0.16, blue: 0.32, alpha: 1).cgColor] as CFArray
    let gradient = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 1])!
    c.drawLinearGradient(gradient, start: CGPoint(x: 0, y: rect.maxY), end: CGPoint(x: rect.maxX, y: 0), options: [])
}

// A broadcast mast with waves to both sides: the app's mark.
func mark(_ c: CGContext, center: CGPoint, size: CGFloat) {
    let accent = NSColor(srgbRed: 0.24, green: 0.55, blue: 1, alpha: 1).cgColor
    c.setLineCap(.round)
    c.setLineJoin(.round)
    for (i, alpha) in [1.0, 0.55].enumerated() {
        let r = size * (0.17 + 0.15 * CGFloat(i))
        c.setLineWidth(size * 0.06)
        c.setStrokeColor(accent.copy(alpha: alpha)!)
        c.addArc(center: center, radius: r, startAngle: -.pi * 0.25, endAngle: .pi * 0.25, clockwise: false)
        c.strokePath()
        c.addArc(center: center, radius: r, startAngle: .pi * 0.75, endAngle: .pi * 1.25, clockwise: false)
        c.strokePath()
    }
    c.setStrokeColor(NSColor.white.cgColor)
    c.setLineWidth(size * 0.05)
    let base = size * 0.42, foot = size * 0.16
    c.move(to: CGPoint(x: center.x - foot, y: center.y - base))
    c.addLine(to: CGPoint(x: center.x, y: center.y))
    c.addLine(to: CGPoint(x: center.x + foot, y: center.y - base))
    c.move(to: CGPoint(x: center.x - foot * 0.55, y: center.y - base * 0.55))
    c.addLine(to: CGPoint(x: center.x + foot * 0.55, y: center.y - base * 0.55))
    c.strokePath()
    c.setFillColor(NSColor.white.cgColor)
    c.fillEllipse(in: CGRect(x: center.x - size * 0.065, y: center.y - size * 0.065, width: size * 0.13, height: size * 0.13))
}

let res = CommandLine.arguments[1]
render(320, 180, to: res + "/drawable-xhdpi/banner.png") { c in
    background(c, CGRect(x: 0, y: 0, width: 320, height: 180), radius: 0)
    mark(c, center: CGPoint(x: 74, y: 100), size: 100)
    let title = NSAttributedString(string: "X1 TV", attributes: [
        .font: NSFont.systemFont(ofSize: 46, weight: .semibold), .foregroundColor: NSColor.white])
    title.draw(at: NSPoint(x: 132, y: 78))
    let sub = NSAttributedString(string: "Live antenna TV", attributes: [
        .font: NSFont.systemFont(ofSize: 17, weight: .regular), .foregroundColor: NSColor(white: 1, alpha: 0.7)])
    sub.draw(at: NSPoint(x: 134, y: 54))
}
render(96, 96, to: res + "/mipmap-xhdpi/icon.png") { c in
    background(c, CGRect(x: 4, y: 4, width: 88, height: 88), radius: 20)
    mark(c, center: CGPoint(x: 48, y: 56), size: 84)
}
