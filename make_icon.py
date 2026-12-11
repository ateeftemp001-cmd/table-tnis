from PIL import Image, ImageDraw

def build_icon():
    size = 256
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    # Dark navy rounded card + blue table court
    d.rounded_rectangle([8, 8, 248, 248], radius=48, fill="#0F2138", outline="#38BDF8", width=6)
    d.polygon([(36, 176), (220, 176), (238, 240), (18, 240)], fill="#1D4ED8")
    d.line([(128, 176), (128, 240)], fill="#60A5FA", width=5)

    # Gold Crown
    crown = [(76, 56), (86, 32), (106, 48), (128, 26), (150, 48), (170, 32), (180, 56)]
    d.polygon(crown, fill="#FBBF24")

    # Paddle handle + red rubber blade
    d.polygon([(134, 152), (154, 138), (188, 186), (168, 200)], fill="#D4A373")
    d.ellipse([58, 66, 168, 174], fill="#B91C1C")
    d.ellipse([63, 70, 163, 170], fill="#EF4444")

    # Cyan motion arc + white ping-pong ball
    d.arc([152, 66, 206, 112], start=200, end=340, fill="#38BDF8", width=6)
    d.ellipse([166, 80, 206, 120], fill="#FFFFFF")

    img.save(
        "icon.ico",
        format="ICO",
        sizes=[(256, 256), (128, 128), (64, 64), (48, 48), (32, 32)],
    )

if __name__ == "__main__":
    build_icon()
