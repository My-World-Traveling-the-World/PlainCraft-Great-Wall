package local.plaincraft.greatwall.client.config;

import static local.plaincraft.greatwall.client.config.GreatWallConfigArt.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import local.plaincraft.greatwall.client.config.GreatWallConfigDraft.Option;
import local.plaincraft.greatwall.client.config.GreatWallConfigDraft.Page;
import local.plaincraft.greatwall.config.GreatWallConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.lwjgl.glfw.GLFW;

/** Mod Menu 和创建世界页共用同一套原生控件。缩放、搜索及确认对话框只重排界面。 */
public final class GreatWallConfigScreen extends Screen {
    private final Screen parent;
    private final GreatWallConfigDraft draft = new GreatWallConfigDraft(GreatWallConfig.get());
    private final EnumMap<Option, Row> rows = new EnumMap<>(Option.class);
    private final EnumMap<Page, Action> tabs = new EnumMap<>(Page.class);
    private final List<AbstractWidget> scrolling = new ArrayList<>();
    private Page page = Page.LENGTH;
    private String query = "";
    private int scroll, maxScroll, dragOffset = -1;
    private int left, right, top, bottom, bannerBottom, railRight, headingTop, listTop, listBottom;
    private int start, end, padding, inputHeight, fieldX, fieldWidth, minRowHeight;
    private int diagramY, diagramHeight;
    private boolean stacked, showMode, saveFailed;
    private int changed, invalid, shown;
    private EditBox search;
    private Action clearSearch, clearFilter, resetPage, cancel, saveButton, finite, infinite;
    private Copy modeCopy;
    private Component heading, countLabel;
    private Row hovered;
    private long hoverSince;

    private GreatWallConfigScreen(Screen parent) {
        super(Component.translatable("screen.plaincraft_great_wall.config"));
        this.parent = parent;
    }

    public static Screen create(Screen parent) {
        return new GreatWallConfigScreen(parent);
    }

    @Override
    protected void init() {
        scrolling.clear();
        hovered = null;
        dragOffset = -1;
        int margin = width < 480 || height < 300 ? 2 : 6;
        int w = Math.min(820, width - margin * 2);
        int h = Math.min(500, height - margin * 2);
        left = (width - w) / 2;
        top = (height - h) / 2;
        right = left + w;
        bottom = top + h;
        padding = Math.clamp(w / 42, 9, 18);
        boolean compact = w < 410;
        boolean shortWindow = h < 300;
        bannerBottom = top + Math.clamp(h * 18 / 100, 35, 90);
        railRight = left + (compact ? 0 : Math.clamp(w * 22 / 100, 106, 148));
        headingTop = bannerBottom + (compact ? 23 : 0);
        listTop = headingTop + Math.clamp(h / 11, 25, 38);
        listBottom = bottom - Math.clamp(h / 10, 28, 40);
        start = railRight + padding;
        end = right - padding;
        inputHeight = shortWindow ? 18 : 20;
        fieldWidth = Math.clamp(w / 5, 108, 136);
        fieldX = end - fieldWidth - 20;
        stacked = fieldX - start < 168;
        minRowHeight = Math.clamp(h / 9, 32, 48);
        diagramHeight = Math.clamp(h / 7, 42, 61);

        int tabHeight = compact ? 19 : Math.clamp(h / 14, 21, 30);
        int tabWidth = compact ? (w - 8) / 3 : railRight - left - 10;
        for (var group : Page.values()) {
            int x = compact ? left + 2 + group.ordinal() * (tabWidth + 2) : left + 5;
            int y = compact ? bannerBottom + 2 : bannerBottom + 7 + group.ordinal() * (tabHeight + 2);
            var tab = new Action(x, y, tabWidth, tabHeight, Component.translatable(group.label), Kind.TAB,
                    () -> choose(group));
            tab.icon = group.icon;
            tabs.put(group, addRenderableWidget(tab));
        }
        int searchWidth = Math.clamp((end - start) * 2 / 5, 118, 155);
        int searchY = (headingTop + listTop - inputHeight) / 2;
        search = addRenderableWidget(new EditBox(font, end - searchWidth + 16, searchY + (inputHeight - 8) / 2,
                searchWidth - 33, 10, text("search")) {
            @Override
            protected boolean clicked(double x, double y) {
                int rightEdge = clearSearch.visible ? clearSearch.getX() : end;
                return x >= getX() - 16 && x < rightEdge && y >= searchY && y < searchY + inputHeight;
            }
        });
        search.setBordered(false);
        search.setHint(text("search"));
        search.setMaxLength(96);
        search.setValue(query);
        search.setResponder(value -> {
            if (query.equals(value)) return;
            query = value;
            scroll = 0;
            refresh();
        });
        clearSearch = addRenderableWidget(new Action(end - 16, searchY, 16, inputHeight, text("clear"),
                Kind.ICON, () -> search.setValue("")));
        clearSearch.icon = CLOSE;
        clearFilter = addRenderableWidget(new Action((start + end) / 2 - 52, (listTop + listBottom) / 2,
                104, inputHeight, text("clear"), Kind.SECONDARY, () -> search.setValue("")));

        int footerY = (listBottom + bottom - inputHeight) / 2;
        int saveWidth = compact ? 57 : 78;
        int cancelWidth = compact ? 46 : 58;
        resetPage = addRenderableWidget(new Action(left + padding, footerY, 90, inputHeight,
                text("resetPage"), Kind.RESET_PAGE, this::confirmReset));
        cancel = addRenderableWidget(new Action(end - saveWidth - 6 - cancelWidth, footerY, cancelWidth,
                inputHeight, CommonComponents.GUI_CANCEL, Kind.SECONDARY, this::onClose));
        saveButton = addRenderableWidget(new Action(end - saveWidth, footerY, saveWidth, inputHeight,
                text("save"), Kind.PRIMARY, this::save));

        modeCopy = copy(text("mode"), text("modeHint"));
        int half = (fieldWidth - 2) / 2;
        finite = moving(new Action(fieldX, 0, half, inputHeight, text("finite"), Kind.MODE,
                () -> set(Option.LENGTH, draft.lastFiniteLength())));
        infinite = moving(new Action(fieldX + half + 2, 0, half, inputHeight, text("infinite"), Kind.MODE,
                () -> set(Option.LENGTH, 0)));
        for (var option : Option.values()) rows.put(option, new Row(option));
        refresh();
    }

    private <T extends AbstractWidget> T moving(T widget) {
        scrolling.add(widget);
        return addWidget(widget);
    }

    private void choose(Page group) {
        page = group;
        if (!query.isEmpty()) search.setValue("");
        else {
            scroll = 0;
            refresh();
        }
    }

    private void set(Option option, int value) {
        rows.get(option).field.setValue(Integer.toString(value));
    }

    private void refresh() {
        String filter = query.strip().toLowerCase(Locale.ROOT);
        boolean searching = !filter.isEmpty();
        clearSearch.visible = !query.isEmpty();
        heading = (searching ? text("results") : Component.translatable(page.label)).copy().withStyle(ChatFormatting.BOLD);
        resetPage.setMessage(text(searching ? "resetResults" : "resetPage"));
        resetPage.setWidth(font.width(resetPage.getMessage()) + 17);
        resetPage.active = false;
        tabs.forEach((group, tab) -> {
            tab.selected = group == page && !searching;
            tab.count = 0;
            tab.dirty = false;
        });
        changed = invalid = shown = 0;
        int y = listTop;
        showMode = page == Page.LENGTH && !searching;
        finite.visible = infinite.visible = showMode;
        finite.selected = draft.bounded();
        infinite.selected = draft.valid(Option.LENGTH) && !finite.selected;
        if (showMode) {
            finite.setY(controlY(y, modeCopy));
            infinite.setY(finite.getY());
            y += modeCopy.height;
        }
        for (var row : rows.values()) {
            var option = row.option;
            var tab = tabs.get(option.page);
            tab.count++;
            if (draft.changed(option)) {
                changed++;
                tab.dirty = true;
            }
            if (!draft.valid(option)) invalid++;
            boolean match = searching ? row.searchable.contains(filter) : option.page == page;
            row.visible(match);
            if (!match) continue;
            shown++;
            row.layout(y, searching);
            resetPage.active |= row.reset.active;
            y += row.copy.height;
            if (showMode && option == Option.PREWARM) {
                diagramY = y + 6;
                y = diagramY + diagramHeight + 3;
            }
        }
        countLabel = text("count", shown);
        clearFilter.visible = shown == 0;
        maxScroll = Math.max(0, y - listBottom);
        int previous = scroll;
        scroll = 0;
        scrollTo(previous);
    }

    private void confirmReset() {
        var options = rows.values().stream().filter(row -> row.field.visible && row.reset.active)
                .map(row -> row.option).toList();
        minecraft.setScreen(new ConfirmScreen(yes -> {
            if (yes) {
                for (var option : options) draft.edit(option, Integer.toString(option.defaultValue));
                saveFailed = false;
            }
            minecraft.setScreen(this);
        }, text("reset"), text("resetHint", options.size()), text("reset"), CommonComponents.GUI_CANCEL));
    }

    @Override
    public void onClose() {
        if (changed == 0) {
            minecraft.setScreen(parent);
            return;
        }
        minecraft.setScreen(new ConfirmScreen(yes -> minecraft.setScreen(yes ? parent : this),
                text("discardTitle"), text("discardHint", changed), text("discard"), CommonComponents.GUI_CANCEL));
    }

    private void save() {
        for (var row : rows.values()) {
            if (!draft.valid(row.option)) {
                if (!row.field.visible) choose(row.option.page);
                scrollTo(row.y - listTop);
                setFocused(row.field);
                return;
            }
        }
        if (draft.save()) minecraft.setScreen(parent);
        else saveFailed = true;
    }

    @Override
    public void renderBackground(GuiGraphics g, int mx, int my, float tick) {
        super.renderBackground(g, mx, my, tick);
        g.fill(left - 2, top - 2, right + 2, bottom + 2, 0xFF070E15);
        g.renderOutline(left - 1, top - 1, right - left + 2, bottom - top + 2, 0xFF46555F);
        banner(g, font, title, left, top, right - left, bannerBottom - top, padding);
        g.fillGradient(left, bannerBottom, right, listBottom, 0xFF231F24, 0xFF0E171F);
        g.fillGradient(railRight, headingTop, right, listBottom, 0xFF232A32, 0xFF17212A);
        if (railRight > left) g.fill(railRight - 1, headingTop, railRight, listBottom, 0xFF040B11);
        g.fill(start, listTop - 1, end, listTop, RULE);
        int textY = (headingTop + listTop - 8) / 2;
        int captionEnd = g.drawString(font, heading, start, textY, TEXT, false);
        if (captionEnd + font.width(countLabel) + 24 <= search.getX()) {
            g.drawString(font, countLabel, captionEnd + 6, textY, MUTED, false);
        }
        int x = search.getX() - 16, y = clearSearch.getY();
        g.fill(x, y, end, y + inputHeight, INPUT);
        g.renderOutline(x, y, end - x, inputHeight, search.isFocused() ? ACCENT : BORDER);
        icon(g, SEARCH, x + 3, textY - 1, 10, MUTED);
        if (!clearSearch.visible) g.drawString(font, "/", end - 11, textY, MUTED, false);
        if (shown == 0) {
            g.drawCenteredString(font, text("empty"), (start + end) / 2, clearFilter.getY() - 15, MUTED);
        }
        g.fill(left, listBottom, right, bottom, 0xFF0E1821);
        g.fill(left, listBottom, right, listBottom + 1, RULE);
        int center = (resetPage.getRight() + cancel.getX()) / 2;
        int statusY = (listBottom + bottom - 8) / 2;
        if (saveFailed) g.drawCenteredString(font, text("saveFailed"), center, statusY, ERROR);
        else if (invalid > 0) g.drawCenteredString(font, text("invalid", invalid), center, statusY, ERROR);
        else if (changed > 0) g.drawCenteredString(font, text("changed", changed), center, statusY, ACCENT);
        else g.drawCenteredString(font, text("unchanged"), center, statusY, MUTED);
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float tick) {
        super.render(g, mx, my, tick);
        g.enableScissor(start - 2, listTop, end + 1, listBottom);
        if (showMode) {
            drawCopy(g, modeCopy, listTop - scroll, TEXT, MUTED, false);
            diagram(g, font, draft, start, diagramY - scroll, end - start, diagramHeight);
        }
        Row hit = null;
        for (var row : rows.values()) {
            if (!row.field.visible || row.y - scroll >= listBottom || row.y + row.copy.height - scroll <= listTop) continue;
            if (row.draw(g, mx, my)) hit = row;
        }
        for (var widget : scrolling) {
            if (widget.visible && widget.getBottom() > listTop && widget.getY() < listBottom) {
                widget.render(g, mx, my, tick);
            }
        }
        g.disableScissor();
        if (maxScroll > 0) {
            int thumb = thumbY();
            g.fill(right - 6, listTop, right - 3, listBottom, 0xFF101920);
            g.fill(right - 6, thumb, right - 3, thumb + thumbHeight(), dragOffset >= 0 ? ACCENT : 0xFF758791);
        }
        if (hovered != hit) {
            hovered = hit;
            hoverSince = Util.getMillis();
        }
        if (hit != null && Util.getMillis() - hoverSince >= 450) setTooltipForNextRenderPass(hit.tooltip);
    }

    private record Copy(Component title, List<FormattedCharSequence> description, int height) {}

    private Copy copy(Component name, Component hint) {
        var lines = font.split(hint, (stacked ? end : fieldX - 7) - start);
        int height = (stacked ? inputHeight : 9) + 3 + lines.size() * 10 + 10;
        return new Copy(name, lines, Math.max(height, minRowHeight));
    }

    private int controlY(int y, Copy copy) {
        return y + (stacked ? 5 : (copy.height - inputHeight) / 2);
    }

    private void drawCopy(GuiGraphics g, Copy copy, int y, int titleColor, int hintColor, boolean dirty) {
        int titleY = stacked ? controlY(y, copy) + (inputHeight - 8) / 2
                : y + (copy.height - 12 - 10 * copy.description.size()) / 2;
        int lastX = g.drawString(font, copy.title, start, titleY, titleColor, false);
        if (dirty) g.fill(lastX + 4, titleY + 2, lastX + 7, titleY + 5, ACCENT);
        int lineY = stacked ? controlY(y, copy) + inputHeight + 3 : titleY + 12;
        for (var line : copy.description) {
            g.drawString(font, line, start, lineY, hintColor, false);
            lineY += 10;
        }
        g.fill(start, y + copy.height - 1, end, y + copy.height, RULE);
    }

    private final class Row {
        final Option option;
        final Component name, hint, unit;
        final String searchable;
        final List<FormattedCharSequence> tooltip;
        final Action decrease, increase, reset;
        final EditBox field;
        Copy copy;
        int y;

        Row(Option option) {
            this.option = option;
            name = Component.translatable(option.label);
            hint = Component.translatable(option.label + ".tooltip");
            unit = option.unit.isEmpty() ? Component.empty() : text(option.unit);
            searchable = String.join(" ", option.id, name.getString(), hint.getString(),
                    Component.translatable(option.page.label).getString()).toLowerCase(Locale.ROOT);
            var value = option == Option.LENGTH ? text("infinite") : Component.literal(Integer.toString(option.defaultValue));
            tooltip = font.split(name.copy().withColor(ACCENT).append("\n").append(hint.copy().withColor(TEXT))
                    .append("\n").append(text("bounds", value, option.min, option.max).copy().withColor(MUTED))
                    .append("\n").append(Component.literal(option.id).withColor(MUTED)), Math.min(235, width - 30));
            int step = inputHeight - 2;
            int numberWidth = fieldWidth - step * 2 - font.width(unit) - 7;
            decrease = moving(new Action(fieldX + 1, 0, step, step, Component.literal("-"), Kind.STEP, () -> step(-1)));
            field = moving(new NumberField(fieldX + step + 3, numberWidth, name));
            field.setValue(draft.input(option));
            field.setResponder(raw -> {
                // 原版 EditBox 在移动光标时也会通知监听器。
                if (draft.input(option).equals(raw)) return;
                draft.edit(option, raw);
                saveFailed = false;
                refresh();
            });
            increase = moving(new Action(fieldX + fieldWidth - step - 1, 0, step, step, Component.literal("+"),
                    Kind.STEP, () -> step(1)));
            reset = moving(new Action(end - 16, 0, 16, inputHeight, text("resetValue", name, value),
                    Kind.ICON, () -> set(option, option.defaultValue)));
            reset.icon = RESET;
            reset.setTooltip(Tooltip.create(reset.getMessage()));
            reset.setTooltipDelay(Duration.ofMillis(350));
        }

        void visible(boolean visible) {
            field.visible = decrease.visible = increase.visible = reset.visible = visible;
        }

        void layout(int y, boolean searching) {
            this.y = y;
            boolean valid = draft.valid(option);
            Component description = searching ? Component.translatable(option.page.label).append(" · ").append(hint) : hint;
            copy = copy(name, valid ? description : text("error", option.min, option.max));
            int fieldY = controlY(y, copy);
            field.setY(fieldY);
            decrease.setY(fieldY + 1);
            increase.setY(fieldY + 1);
            reset.setY(fieldY);
            field.active = draft.enabled(option);
            field.setEditable(field.active);
            field.setTextColor(valid ? ACCENT : ERROR);
            field.setTextColorUneditable(DISABLED);
            decrease.active = field.active && (!valid || draft.value(option) > option.min);
            increase.active = field.active && (!valid || draft.value(option) < option.max);
            reset.active = !draft.atDefault(option);
        }

        void step(int direction) {
            if (field.active) set(option, Math.clamp((long) draft.value(option) + direction, option.min, option.max));
        }

        boolean draw(GuiGraphics g, int mx, int my) {
            int topY = y - scroll;
            boolean over = inList(my) && my >= topY && my < topY + copy.height && mx >= start && mx < end;
            boolean overText = over && (mx < fieldX || (stacked && my >= field.getBottom()));
            if (over) g.fill(start - 2, topY, end, topY + copy.height, 0x08FFFFFF);
            boolean valid = draft.valid(option);
            int color = overText ? ACCENT : field.active ? TEXT : MUTED;
            drawCopy(g, copy, topY, color, !valid ? ERROR : field.active ? MUTED : DISABLED, draft.changed(option));
            int fieldY = field.getY();
            g.fill(fieldX, fieldY, fieldX + fieldWidth, fieldY + inputHeight, INPUT);
            g.renderOutline(fieldX, fieldY, fieldWidth, inputHeight, !valid ? ERROR : field.isFocused() ? ACCENT : BORDER);
            g.drawString(font, unit, field.getRight() + 1, fieldY + (inputHeight - 8) / 2,
                    field.active ? MUTED : DISABLED, false);
            return overText;
        }
    }

    /** 编辑框原生维护光标、剪贴板和选区。居中偏移对绘制和鼠标定位同时生效。 */
    private final class NumberField extends EditBox {
        NumberField(int x, int w, Component name) {
            super(GreatWallConfigScreen.this.font, x, 0, w, inputHeight, name);
            setBordered(false);
        }

        private int offset() { return Math.max(0, (getWidth() - font.width(getValue())) / 2); }

        @Override
        protected boolean clicked(double x, double y) { return inList(y) && super.clicked(x, y); }

        @Override
        public void onClick(double x, double y) { super.onClick(x - offset(), y); }

        @Override
        public void renderWidget(GuiGraphics g, int mx, int my, float tick) {
            g.pose().pushPose();
            g.pose().translate(offset(), (inputHeight - 8) / 2, 0);
            super.renderWidget(g, mx, my, tick);
            g.pose().popPose();
        }
    }

    private enum Kind { TAB, MODE, ICON, STEP, RESET_PAGE, PRIMARY, SECONDARY }

    private final class Action extends Button {
        final Kind kind;
        int icon, count;
        boolean selected, dirty;

        Action(int x, int y, int w, int h, Component caption, Kind kind, Runnable action) {
            super(x, y, w, h, caption, button -> action.run(), DEFAULT_NARRATION);
            this.kind = kind;
        }

        @Override
        protected boolean clicked(double x, double y) {
            return (!scrolling.contains(this) || inList(y)) && super.clicked(x, y);
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mx, int my, float tick) {
            int x = getX(), y = getY(), center = y + height / 2;
            boolean hot = active && (isHovered() || isFocused() && minecraft.getLastInputType().isKeyboard());
            int color = !active ? DISABLED : selected || hot ? ACCENT : MUTED;
            if (kind == Kind.TAB) {
                if (selected || hot) {
                    horizontalGradient(g, x, y, width, height, selected ? 0xFF653D32 : 0xFF33313A, 0xFF30282A);
                    g.renderOutline(x, y, width, height, 0xFF684737);
                    if (selected) g.fill(x, y, x + 2, getBottom(), ACCENT);
                }
                icon(g, icon, x + 5, center - 6, 12, color);
                int last = g.drawString(font, getMessage(), x + 21, center - 4, color, false);
                if (dirty) g.fill(last + 3, center - 2, last + 6, center + 1, ACCENT);
                g.drawString(font, String.valueOf(count), getRight() - 11, center - 4, color, false);
            } else if (kind == Kind.ICON) {
                icon(g, icon, x + (width - 11) / 2, center - 5, 11, color);
            } else if (kind == Kind.RESET_PAGE) {
                icon(g, RESET, x, center - 5, 11, color);
                g.drawString(font, getMessage(), x + 15, center - 4, color, false);
            } else {
                boolean primary = kind == Kind.PRIMARY;
                boolean step = kind == Kind.STEP;
                int fill = primary ? ACCENT : selected || step && hot ? 0xFF673B2E : active ? 0xFF2D3D48 : 0xFF20303A;
                g.fill(x, y, getRight(), getBottom(), fill);
                g.fill(x, y, getRight(), y + 1, primary ? 0x60FFFFFF : 0x24FFFFFF);
                g.fill(x, getBottom() - 2, getRight(), getBottom(), 0x30000000);
                if (!step || hot) g.renderOutline(x, y, width, height, hot ? TEXT : selected || primary ? ACCENT : BORDER);
                int labelX = x + (width - font.width(getMessage())) / 2;
                if (primary) {
                    labelX += 7;
                    icon(g, CHECK, labelX - 14, center - 5, 11, 0xFF09212A);
                }
                g.drawString(font, getMessage(), labelX, center - 4, primary ? 0xFF09212A : active ? TEXT : DISABLED, false);
            }
        }
    }

    private boolean inList(double y) { return y >= listTop && y < listBottom; }

    private int thumbHeight() {
        int viewport = listBottom - listTop;
        return Math.max(12, viewport * viewport / (viewport + maxScroll));
    }

    private int thumbY() {
        return listTop + scroll * (listBottom - listTop - thumbHeight()) / maxScroll;
    }

    private void scrollTo(int value) {
        int next = Math.clamp(value, 0, maxScroll);
        for (var widget : scrolling) widget.setY(widget.getY() + scroll - next);
        scroll = next;
        if (getFocused() instanceof AbstractWidget widget && scrolling.contains(widget)
                && (!widget.visible || widget.getBottom() <= listTop || widget.getY() >= listBottom)) {
            clearFocus();
        }
    }

    private void dragThumb(double y) {
        int travel = listBottom - listTop - thumbHeight();
        scrollTo((int) Math.round((y - listTop - dragOffset) * maxScroll / Math.max(1, travel)));
    }

    @Override
    public boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (!inList(y) || x < railRight || x >= right || maxScroll == 0) return super.mouseScrolled(x, y, dx, dy);
        scrollTo(scroll - (int) Math.round(dy * minRowHeight));
        return true;
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        // 原版在按钮回调结束后会将焦点交给按钮；校验失败时应由待修正的输入框持有焦点。
        if (button == 0 && invalid > 0 && saveButton.isMouseOver(x, y)) {
            save();
            return true;
        }
        if (button == 0 && maxScroll > 0 && inList(y) && x >= right - 8 && x < right) {
            dragOffset = y >= thumbY() && y < thumbY() + thumbHeight() ? (int) y - thumbY() : thumbHeight() / 2;
            dragThumb(y);
            return true;
        }
        boolean handled = super.mouseClicked(x, y, button);
        if (handled && (getFocused() == clearSearch || getFocused() == clearFilter)) setFocused(search);
        if (!handled && button == 0) {
            clearFocus();
            if (hovered != null) hoverSince = 0;
        }
        return handled;
    }

    @Override
    public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
        if (dragOffset < 0) return super.mouseDragged(x, y, button, dx, dy);
        dragThumb(y);
        return true;
    }

    @Override
    public boolean mouseReleased(double x, double y, int button) {
        dragOffset = -1;
        return super.mouseReleased(x, y, button);
    }

    @Override
    protected void changeFocus(ComponentPath path) {
        super.changeFocus(path);
        if (getFocused() instanceof AbstractWidget widget && scrolling.contains(widget)) {
            if (widget.getY() < listTop) scrollTo(scroll + widget.getY() - listTop - 5);
            if (widget.getBottom() > listBottom) scrollTo(scroll + widget.getBottom() - listBottom + 5);
        }
    }

    @Override
    public boolean charTyped(char character, int modifiers) {
        if (character == '/' && !(getFocused() instanceof EditBox)) {
            setFocused(search);
            return true;
        }
        return super.charTyped(character, modifiers);
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (key == GLFW.GLFW_KEY_ESCAPE && !query.isEmpty()) {
            search.setValue("");
            clearFocus();
            return true;
        }
        if (key == GLFW.GLFW_KEY_PAGE_DOWN || key == GLFW.GLFW_KEY_PAGE_UP) {
            int delta = listBottom - listTop - minRowHeight;
            scrollTo(scroll + (key == GLFW.GLFW_KEY_PAGE_DOWN ? delta : -delta));
            return true;
        }
        if (key == GLFW.GLFW_KEY_UP || key == GLFW.GLFW_KEY_DOWN) {
            for (var row : rows.values()) {
                if (row.field.isFocused()) {
                    row.step(key == GLFW.GLFW_KEY_UP ? 1 : -1);
                    return true;
                }
            }
        }
        if (getFocused() instanceof EditBox && (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER)) {
            clearFocus();
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }
}
