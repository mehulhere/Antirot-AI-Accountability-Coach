import SwiftUI
import WidgetKit

struct CurrentTaskEntry: TimelineEntry {
    let date: Date
    let snapshot: CurrentTaskSnapshot
}

struct CurrentTaskProvider: TimelineProvider {
    func placeholder(in context: Context) -> CurrentTaskEntry {
        CurrentTaskEntry(
            date: Date(),
            snapshot: CurrentTaskSnapshot(
                title: "Fix auth bugs",
                subtitle: "Start with one failing test.",
                mode: "working",
                dueAt: Date().addingTimeInterval(45 * 60)
            )
        )
    }

    func getSnapshot(in context: Context, completion: @escaping (CurrentTaskEntry) -> Void) {
        completion(CurrentTaskEntry(date: Date(), snapshot: SharedTaskStore.read()))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<CurrentTaskEntry>) -> Void) {
        let entry = CurrentTaskEntry(date: Date(), snapshot: SharedTaskStore.read())
        let nextUpdate = Calendar.current.date(byAdding: .minute, value: 15, to: Date()) ?? Date().addingTimeInterval(900)
        completion(Timeline(entries: [entry], policy: .after(nextUpdate)))
    }
}

struct CurrentTaskWidgetView: View {
    let entry: CurrentTaskEntry

    private var modeColor: Color {
        entry.snapshot.mode.lowercased() == "idle" ? .arTextSecondary : .arAccent
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Text(entry.snapshot.mode.uppercased())
                    .font(.system(size: 9, weight: .bold))
                    .tracking(0.8)
                    .foregroundStyle(modeColor)

                Spacer()

                Text(entry.snapshot.updatedAt, style: .time)
                    .font(.system(size: 9, weight: .medium))
                    .foregroundStyle(Color.arTextSecondary)
            }

            Text(entry.snapshot.title)
                .font(.system(size: 15, weight: .bold))
                .foregroundStyle(Color.arTextPrimary)
                .lineLimit(2)
                .minimumScaleFactor(0.8)

            Text(entry.snapshot.subtitle)
                .font(.system(size: 11))
                .foregroundStyle(Color.arTextSecondary)
                .lineLimit(2)

            Spacer(minLength: 0)

            if let dueAt = entry.snapshot.dueAt {
                HStack(spacing: 4) {
                    Image(systemName: "clock")
                        .font(.system(size: 9))
                    Text(dueAt, style: .relative)
                        .font(.system(size: 9, weight: .medium))
                }
                .foregroundStyle(modeColor)
            }
        }
        .containerBackground(for: .widget) {
            Color.arBg
        }
    }
}

struct AntirotCurrentTaskWidget: Widget {
    let kind = "AntirotCurrentTaskWidget"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: CurrentTaskProvider()) { entry in
            CurrentTaskWidgetView(entry: entry)
        }
        .configurationDisplayName("Antirot Current Task")
        .description("Shows what Antirot expects you to be doing right now.")
        .supportedFamilies([.systemSmall, .systemMedium])
    }
}

@main
struct AntirotWidgetBundle: WidgetBundle {
    var body: some Widget {
        AntirotCurrentTaskWidget()
    }
}
