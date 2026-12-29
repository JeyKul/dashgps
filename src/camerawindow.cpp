#include "camerawindow.h"

#include "mapwidget.h"
#include "mjpegview.h"

#include <QCloseEvent>
#include <QComboBox>
#include <QCryptographicHash>
#include <QDialog>
#include <QDialogButtonBox>
#include <QDir>
#include <QFileDialog>
#include <QFileInfo>
#include <QFormLayout>
#include <QHBoxLayout>
#include <QHeaderView>
#include <QInputDialog>
#include <QLabel>
#include <QLineEdit>
#include <QLocale>
#include <QMessageBox>
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QProgressBar>
#include <QProgressDialog>
#include <QRegularExpression>
#include <QPushButton>
#include <QSaveFile>
#include <QSettings>
#include <QSplitter>
#include <QStackedWidget>
#include <QStandardPaths>
#include <QTabWidget>
#include <QTreeWidget>
#include <QVBoxLayout>

namespace {

// "20260101120000_000001F.MP4" -> start time and the key shared by front and rear
QString pairKey(const QString &name) { return name.section(QLatin1Char('_'), 0, 0); }

QDateTime startFromName(const QString &name) {
    QDateTime t = QDateTime::fromString(pairKey(name), QStringLiteral("yyyyMMddHHmmss"));
    return t;
}

QString friendlySetting(const QString &name) {
    static const QHash<QString, QString> names = {
        {QStringLiteral("MOVIE_SIZE"), QObject::tr("Video resolution")},
        {QStringLiteral("MOVIE_CYCLIC_REC"), QObject::tr("Clip length")},
        {QStringLiteral("MOVIE_AUDIO"), QObject::tr("Record sound")},
        {QStringLiteral("MOVIE_DATEIMPRINT"), QObject::tr("Date and time in the video")},
        {QStringLiteral("GSENSOR"), QObject::tr("Impact sensor sensitivity")},
        {QStringLiteral("Speed Unit"), QObject::tr("Speed unit")},
        {QStringLiteral("MOVIE_WDR"), QObject::tr("Wide dynamic range")},
        {QStringLiteral("MOVIE_EV"), QObject::tr("Exposure")},
        {QStringLiteral("MOVIE_MOTION_DET"), QObject::tr("Motion detection")},
        {QStringLiteral("PARKING_MODE"), QObject::tr("Parking mode")},
    };
    return names.value(name, name);
}

QString friendlyOption(const QString &id) {
    static const QHash<QString, QString> o = {
        {QStringLiteral("OFF"), QObject::tr("Off")}, {QStringLiteral("ON"), QObject::tr("On")},
        {QStringLiteral("LOW"), QObject::tr("Low")}, {QStringLiteral("MED"), QObject::tr("Medium")},
        {QStringLiteral("HIGH"), QObject::tr("High")},
        {QStringLiteral("1MIN"), QObject::tr("1 minute")}, {QStringLiteral("3MIN"), QObject::tr("3 minutes")},
        {QStringLiteral("5MIN"), QObject::tr("5 minutes")},
    };
    return o.value(id, id);
}

QString fmtBytes(qint64 b) { return QLocale().formattedDataSize(b, 1, QLocale::DataSizeTraditionalFormat); }

// The camera's own path form for commands: A:\CARDV\Movie_F\X.MP4
QString cardPath(const QString &urlPath) {
    QString p = urlPath;
    return QStringLiteral("A:") + p.replace(QLatin1Char('/'), QLatin1Char('\\'));
}

} // namespace

CameraWindow::CameraWindow(QWidget *parent)
    : QWidget(parent, Qt::Window), m_cam(new CamClient(this)), m_dlNet(new QNetworkAccessManager(this)) {
    setWindowTitle(tr("Dashcam over Wi-Fi"));
    resize(1100, 700);

    m_stack = new QStackedWidget;
    m_stack->addWidget(buildConnectPage());
    m_tabs = new QTabWidget;
    m_tabs->addTab(buildLive(), tr("&Live view"));
    m_tabs->addTab(buildFiles(), tr("&Recordings"));
    m_tabs->addTab(buildSettings(), tr("&Settings"));
    m_tabs->addTab(buildDevice(), tr("&Device"));
    connect(m_tabs, &QTabWidget::currentChanged, this, &CameraWindow::pageChanged);
    m_stack->addWidget(m_tabs);

    m_statusLbl = new QLabel;
    m_statusLbl->setContentsMargins(8, 4, 8, 4);
    auto *l = new QVBoxLayout(this);
    l->setContentsMargins(0, 0, 0, 0);
    l->setSpacing(0);
    l->addWidget(m_stack, 1);
    l->addWidget(m_statusLbl);

    connect(m_cam, &CamClient::connected, this, &CameraWindow::onConnected);
    connect(m_cam, &CamClient::disconnected, this, &CameraWindow::onDisconnected);
    connect(m_cam, &CamClient::connectFailed, this, [this](const QString &why) {
        m_connectBtn->setEnabled(true);
        m_connectMsg->setText(tr("<b>No dashcam found.</b><br>%1<br><br>"
                                 "Turn on the camera's Wi-Fi and connect this computer to its network "
                                 "(usually called <i>REDTIGER-…</i>, password <i>12345678</i>), then try again.").arg(why.toHtmlEscaped()));
        // keep pending actions until the user gives up
    });
    connect(m_cam, &CamClient::recordingChanged, this, &CameraWindow::setRecordingUi);
    connect(m_cam, &CamClient::listingProgress, this, [this](int n, const QString &folder) {
        m_fileInfo->setText(tr("Reading the card… %1 (%n file(s) so far)", nullptr, n).arg(folder));
    });
    connect(m_cam, &CamClient::liveGps, this, [this](const LiveGps &g) {
        bool mph = QSettings().value("mph").toBool();
        m_liveSpeed->setText(g.fix ? QString::number(qRound(mph ? g.speedKmh / 1.609344 : g.speedKmh)) + (mph ? tr(" mph") : tr(" km/h"))
                                   : QStringLiteral("–"));
        m_liveInfo->setText(g.fix ? tr("%1 satellites · %2, %3 · %4 m").arg(g.satellites).arg(g.lat, 0, 'f', 5).arg(g.lon, 0, 'f', 5).arg(qRound(g.altitude))
                                  : tr("Waiting for GPS signal (%n satellite(s))", nullptr, g.satellites));
        m_liveG->setText(tr("G-force  X %1   Y %2   Z %3").arg(g.gx, 0, 'f', 2).arg(g.gy, 0, 'f', 2).arg(g.gz, 0, 'f', 2));
        m_liveMap->setCar(g.lat, g.lon, g.course, g.fix);
        m_liveMap->setVisible(g.fix);
        m_noGpsLbl->setVisible(!g.fix);
        if (g.fix && m_liveMap->zoom() < 10) m_liveMap->setZoom(16);
    });
}

CameraWindow::~CameraWindow() = default;

void CameraWindow::setMapDark(bool dark) { m_liveMap->setDark(dark); }

QWidget *CameraWindow::buildConnectPage() {
    auto *w = new QWidget;
    auto *l = new QVBoxLayout(w);
    l->addStretch();
    auto *title = new QLabel(tr("Connect to your dashcam"));
    QFont f = title->font();
    f.setPointSizeF(f.pointSizeF() * 1.6);
    f.setBold(true);
    title->setFont(f);
    title->setAlignment(Qt::AlignCenter);
    l->addWidget(title);
    m_connectMsg = new QLabel(tr("1. Turn on Wi-Fi on the camera.<br>"
                                 "2. Connect this computer to the camera's Wi-Fi network "
                                 "(usually <i>REDTIGER-…</i>, password <i>12345678</i>).<br>"
                                 "3. Click Connect."));
    m_connectMsg->setWordWrap(true);
    m_connectMsg->setAlignment(Qt::AlignCenter);
    m_connectMsg->setMaximumWidth(560);
    l->addWidget(m_connectMsg, 0, Qt::AlignHCenter);
    m_connectBtn = new QPushButton(tr("&Connect"));
    m_connectBtn->setDefault(true);
    m_connectBtn->setMinimumWidth(180);
    connect(m_connectBtn, &QPushButton::clicked, this, &CameraWindow::tryConnect);
    l->addSpacing(12);
    l->addWidget(m_connectBtn, 0, Qt::AlignHCenter);
    l->addStretch();
    return w;
}

QWidget *CameraWindow::buildLive() {
    m_live = new MjpegView;
    m_liveMap = new MapWidget;
    m_liveMap->setFollow(true);
    m_liveMap->setZoom(16);
    m_liveMap->setAccessibleName(tr("Map with the camera's live position"));

    m_recLbl = new QLabel;
    m_liveSpeed = new QLabel(QStringLiteral("–"));
    QFont f = m_liveSpeed->font();
    f.setPointSizeF(f.pointSizeF() * 2.2);
    f.setBold(true);
    m_liveSpeed->setFont(f);
    m_liveInfo = new QLabel;
    m_liveInfo->setWordWrap(true);
    m_liveG = new QLabel;

    m_recBtn = new QPushButton(tr("Stop recording"));
    connect(m_recBtn, &QPushButton::clicked, this, &CameraWindow::toggleRecording);
    auto *photo = new QPushButton(tr("Take photo"));
    connect(photo, &QPushButton::clicked, this, &CameraWindow::takePhoto);
    auto *switchCam = new QPushButton(tr("Switch camera view"));
    switchCam->setToolTip(tr("Front, rear, or both in the live view"));
    connect(switchCam, &QPushButton::clicked, this, [this] {
        m_cam->fetchStatus([this](bool ok, const QMap<int, int> &st) {
            int next = ok ? st.value(3028) % 3 + 1 : 1;  // same cycling as the official app
            m_cam->command(3028, {{QStringLiteral("par"), QString::number(next)}}, [this](const CamReply &r) {
                if (!r.ok) report(r, QString());
            });
        });
    });

    m_noGpsLbl = new QLabel(tr("The map appears as soon as the camera has GPS reception."));
    m_noGpsLbl->setWordWrap(true);
    m_noGpsLbl->setAlignment(Qt::AlignCenter);
    m_liveMap->hide();

    auto *side = new QWidget;
    auto *sl = new QVBoxLayout(side);
    sl->addWidget(m_recLbl);
    sl->addWidget(m_liveSpeed);
    sl->addWidget(m_liveInfo);
    sl->addWidget(m_liveG);
    sl->addWidget(m_liveMap, 1);
    sl->addWidget(m_noGpsLbl, 1);
    auto *bl = new QHBoxLayout;
    bl->addWidget(m_recBtn);
    bl->addWidget(photo);
    sl->addLayout(bl);
    sl->addWidget(switchCam);

    auto *hint = new QLabel(tr("<b>What the camera sees right now.</b> To watch recordings, open the "
                               "<i>Recordings</i> tab and click <i>Play in DashGPS</i>."));
    hint->setWordWrap(true);
    hint->setContentsMargins(8, 6, 8, 6);

    auto *split = new QSplitter;
    split->addWidget(m_live);
    split->addWidget(side);
    split->setStretchFactor(0, 3);
    split->setStretchFactor(1, 1);
    auto *w = new QWidget;
    auto *l = new QVBoxLayout(w);
    l->setContentsMargins(0, 0, 0, 0);
    l->addWidget(hint);
    l->addWidget(split, 1);
    return w;
}

QWidget *CameraWindow::buildFiles() {
    auto *hint = new QLabel(tr("<b>Recordings on the camera's card.</b><br>"
                               "<b>Play</b> streams the video over Wi-Fi right away; the route shows up on the map a moment later.<br>"
                               "<b>Download &amp; show map</b> copies the recording to this computer first and then plays it with the map.<br>"
                               "<b>Download</b> only saves the files."));
    hint->setWordWrap(true);

    m_fileTree = new QTreeWidget;
    m_fileTree->setColumnCount(3);
    m_fileTree->setHeaderLabels({tr("Recording"), tr("Cameras"), tr("Size")});
    m_fileTree->header()->setSectionResizeMode(0, QHeaderView::Stretch);
    m_fileTree->setSelectionMode(QAbstractItemView::ExtendedSelection);
    m_fileTree->setUniformRowHeights(true);
    m_fileTree->setAccessibleName(tr("Recordings on the camera, grouped by day"));
    connect(m_fileTree, &QTreeWidget::itemSelectionChanged, this, &CameraWindow::selectionChanged);
    connect(m_fileTree, &QTreeWidget::itemActivated, this, [this](QTreeWidgetItem *it) {
        if (it->parent()) playInPlayer();  // Enter / double click = Play
    });

    m_fileInfo = new QLabel;
    m_fileInfo->setWordWrap(true);
    m_fileProgress = new QProgressBar;
    m_fileProgress->hide();

    m_refreshBtn = new QPushButton(tr("Refresh"));
    connect(m_refreshBtn, &QPushButton::clicked, this, &CameraWindow::loadFiles);
    m_playBtn = new QPushButton(tr("▶  Play"));
    m_playBtn->setDefault(true);
    m_playBtn->setToolTip(tr("Stream the selected recording in the player (Enter)"));
    connect(m_playBtn, &QPushButton::clicked, this, &CameraWindow::playInPlayer);
    m_mapBtn = new QPushButton(tr("Download && show map"));
    m_mapBtn->setToolTip(tr("Copy the selected recordings to this computer, then play them with the map"));
    connect(m_mapBtn, &QPushButton::clicked, this, [this] { downloadSelected(true); });
    m_downloadBtn = new QPushButton(tr("Download…"));
    m_downloadBtn->setToolTip(tr("Only copy the selected recordings to a folder"));
    connect(m_downloadBtn, &QPushButton::clicked, this, [this] { downloadSelected(false); });
    m_deleteBtn = new QPushButton(tr("Delete…"));
    connect(m_deleteBtn, &QPushButton::clicked, this, &CameraWindow::deleteSelected);
    m_playBtn->setEnabled(false);
    m_mapBtn->setEnabled(false);
    m_downloadBtn->setEnabled(false);
    m_deleteBtn->setEnabled(false);

    auto *w = new QWidget;
    auto *l = new QVBoxLayout(w);
    l->addWidget(hint);
    l->addWidget(m_fileTree, 1);
    l->addWidget(m_fileInfo);
    l->addWidget(m_fileProgress);
    auto *bl = new QHBoxLayout;
    bl->addWidget(m_refreshBtn);
    bl->addStretch();
    bl->addWidget(m_deleteBtn);
    bl->addWidget(m_downloadBtn);
    bl->addWidget(m_mapBtn);
    bl->addWidget(m_playBtn);
    l->addLayout(bl);
    return w;
}

QWidget *CameraWindow::buildSettings() {
    auto *w = new QWidget;
    auto *l = new QVBoxLayout(w);
    m_settingsMsg = new QLabel(tr("Changing a setting pauses recording for a moment."));
    m_settingsMsg->setWordWrap(true);
    l->addWidget(m_settingsMsg);
    m_settingsBox = new QWidget;
    m_settingsForm = new QFormLayout(m_settingsBox);
    l->addWidget(m_settingsBox);
    auto *sync = new QPushButton(tr("Set camera clock to this computer's time"));
    connect(sync, &QPushButton::clicked, this, &CameraWindow::syncClock);
    l->addWidget(sync, 0, Qt::AlignLeft);
    l->addStretch();
    return w;
}

QWidget *CameraWindow::buildDevice() {
    auto *w = new QWidget;
    auto *l = new QVBoxLayout(w);
    auto *box = new QWidget;
    m_deviceForm = new QFormLayout(box);
    l->addWidget(box);
    auto *wifi = new QPushButton(tr("Change Wi-Fi name and password…"));
    connect(wifi, &QPushButton::clicked, this, &CameraWindow::changeWifi);
    auto *fwCheck = new QPushButton(tr("Check for firmware update…"));
    connect(fwCheck, &QPushButton::clicked, this, &CameraWindow::checkFirmware);
    auto *fwFile = new QPushButton(tr("Install firmware from file…"));
    connect(fwFile, &QPushButton::clicked, this, &CameraWindow::installFirmwareFile);
    auto *fmt = new QPushButton(tr("Format SD card…"));
    connect(fmt, &QPushButton::clicked, this, &CameraWindow::formatCard);
    auto *reset = new QPushButton(tr("Factory reset…"));
    connect(reset, &QPushButton::clicked, this, &CameraWindow::factoryReset);
    for (auto *b : {fwCheck, fwFile, wifi, fmt, reset}) l->addWidget(b, 0, Qt::AlignLeft);
    l->addStretch();
    return w;
}

void CameraWindow::showPage(Page p) {
    show();
    raise();
    activateWindow();
    m_tabs->setCurrentIndex(int(p));
    if (!m_cam->isConnected()) tryConnect();
    else pageChanged(int(p));
}

void CameraWindow::whenConnected(std::function<void()> fn) {
    if (m_cam->isConnected()) { fn(); return; }
    m_pending.append(std::move(fn));
    show();
    raise();
    tryConnect();
}

void CameraWindow::tryConnect() {
    if (m_cam->isConnected()) return;
    m_stack->setCurrentIndex(0);
    m_connectBtn->setEnabled(false);
    m_connectMsg->setText(tr("Looking for the camera…"));
    m_cam->connectTo();
}

void CameraWindow::onConnected() {
    m_stack->setCurrentIndex(1);
    m_connectBtn->setEnabled(true);
    m_statusLbl->setText(tr("Connected to the camera at %1").arg(m_cam->host()));
    m_cam->fetchStatus([this](bool ok, const QMap<int, int> &st) {
        if (ok) setRecordingUi(st.value(2001) == 1);
    });
    pageChanged(m_tabs->currentIndex());
    auto pending = m_pending;
    m_pending.clear();
    for (auto &fn : pending) fn();
}

void CameraWindow::onDisconnected() {
    m_live->stop();
    m_statusLbl->setText(tr("Connection to the camera lost. Reconnecting when it is back in range…"));
}

void CameraWindow::pageChanged(int index) {
    if (!m_cam->isConnected()) return;
    if (index == Live) m_live->start(m_cam->liveUrl());
    else m_live->stop();
    if (index == Files && !m_filesLoaded && !m_filesLoading) loadFiles();
    if (index == Settings) loadSettings();
    if (index == Device) loadDevice();
}

void CameraWindow::setRecordingUi(bool on) {
    m_recording = on;
    m_recLbl->setText(on ? tr("<span style='color:#d32f2f'>●</span> Recording") : tr("Not recording"));
    m_recBtn->setText(on ? tr("Stop recording") : tr("Start recording"));
}

void CameraWindow::toggleRecording() {
    whenConnected([this] {
        m_cam->setRecording(!m_recording, [this](const CamReply &r) { if (!r.ok) report(r, QString()); });
    });
}

void CameraWindow::takePhoto() {
    whenConnected([this] {
        m_cam->command(2017, {}, [this](const CamReply &r) { report(r, tr("Photo taken.")); });
    });
}

void CameraWindow::syncClock() {
    whenConnected([this] {
        m_cam->syncTime([this](const CamReply &r) { report(r, tr("The camera clock is now set to %1.")
                                                         .arg(QLocale().toString(QDateTime::currentDateTime(), QLocale::ShortFormat))); });
    });
}

void CameraWindow::report(const CamReply &r, const QString &success) {
    if (r.ok) {
        if (!success.isEmpty()) m_statusLbl->setText(success);
    } else {
        QMessageBox::warning(this, tr("Camera"), r.error.isEmpty() ? tr("The camera did not accept this.") : r.error);
    }
}

// ---- files ----

void CameraWindow::loadFiles() {
    m_filesLoading = true;
    m_refreshBtn->setEnabled(false);
    m_fileInfo->setText(tr("Reading the card… this takes about half a minute for a full card."));
    m_cam->fetchFiles([this](bool ok, const QList<CamFile> &files) {
        m_filesLoading = false;
        m_refreshBtn->setEnabled(true);
        if (!ok) { m_fileInfo->setText(tr("Could not read the file list from the camera.")); return; }
        QMap<QString, Pair> byKey;
        for (const CamFile &f : files) {
            QString ext = f.name.section(QLatin1Char('.'), -1).toLower();
            if (ext != QLatin1String("mp4") && ext != QLatin1String("mov") && ext != QLatin1String("ts")) continue;
            Pair &p = byKey[pairKey(f.name) + (f.locked ? QStringLiteral("L") : QString())];
            p.start = startFromName(f.name);
            if (f.rear) { p.rear = f; p.hasRear = true; }
            else { p.front = f; p.hasFront = true; }
        }
        m_pairs = byKey.values();
        std::sort(m_pairs.begin(), m_pairs.end(), [](const Pair &a, const Pair &b) { return a.start > b.start; });
        m_filesLoaded = true;
        fillFileList();
        if (m_afterFiles) {
            auto fn = std::move(m_afterFiles);
            m_afterFiles = nullptr;
            fn();
        }
    });
}

void CameraWindow::fillFileList() {
    m_fileTree->clear();
    QTreeWidgetItem *day = nullptr;
    QDate lastDay;
    qint64 total = 0;
    for (int i = 0; i < m_pairs.size(); ++i) {
        const Pair &p = m_pairs[i];
        QDate d = p.start.date();
        if (!day || d != lastDay) {
            day = new QTreeWidgetItem(m_fileTree, {d.isValid() ? QLocale().toString(d, QLocale::LongFormat) : tr("Unknown date")});
            day->setFlags(Qt::ItemIsEnabled | Qt::ItemIsSelectable);
            QFont f = day->font(0);
            f.setBold(true);
            day->setFont(0, f);
            day->setFirstColumnSpanned(true);
            lastDay = d;
        }
        qint64 size = (p.hasFront ? p.front.size : 0) + (p.hasRear ? p.rear.size : 0);
        total += size;
        QString cams = p.hasFront && p.hasRear ? tr("front + rear") : p.hasFront ? tr("front") : tr("rear");
        QString label = p.start.isValid() ? QLocale().toString(p.start.time(), QLocale::ShortFormat) : (p.hasFront ? p.front.name : p.rear.name);
        if ((p.hasFront && p.front.locked) || (p.hasRear && p.rear.locked)) label += QStringLiteral("  🔒");
        auto *it = new QTreeWidgetItem(day, {label, cams, fmtBytes(size)});
        it->setData(0, Qt::UserRole, i);
    }
    for (int i = 0; i < m_fileTree->topLevelItemCount(); ++i) {
        auto *top = m_fileTree->topLevelItem(i);
        top->setText(0, top->text(0) + QStringLiteral("  (%1)").arg(top->childCount()));
    }
    if (m_fileTree->topLevelItemCount()) m_fileTree->topLevelItem(0)->setExpanded(true);
    m_fileInfo->setText(tr("%n recording(s), %1 on the card.", nullptr, m_pairs.size())
                            .arg(fmtBytes(total)));
}

QList<CameraWindow::Pair> CameraWindow::selectedPairs() const {
    QList<int> idx;
    for (auto *it : m_fileTree->selectedItems()) {
        if (it->parent()) idx << it->data(0, Qt::UserRole).toInt();
        else for (int j = 0; j < it->childCount(); ++j) idx << it->child(j)->data(0, Qt::UserRole).toInt();
    }
    std::sort(idx.begin(), idx.end());
    idx.erase(std::unique(idx.begin(), idx.end()), idx.end());
    QList<Pair> out;
    for (int i : idx) out << m_pairs.value(i);
    // oldest first, the order they were driven
    std::sort(out.begin(), out.end(), [](const Pair &a, const Pair &b) { return a.start < b.start; });
    return out;
}

void CameraWindow::selectionChanged() {
    QList<Pair> sel = selectedPairs();
    m_playBtn->setEnabled(!sel.isEmpty());
    m_mapBtn->setEnabled(!sel.isEmpty() && !m_dlReply);
    m_downloadBtn->setEnabled(!sel.isEmpty() && !m_dlReply);
    m_deleteBtn->setEnabled(!sel.isEmpty() && !m_dlReply);
    if (sel.isEmpty()) return;
    qint64 size = 0;
    for (auto &p : sel) size += (p.hasFront ? p.front.size : 0) + (p.hasRear ? p.rear.size : 0);
    m_fileInfo->setText(tr("%n recording(s) selected, %1", nullptr, sel.size()).arg(fmtBytes(size)));
}

void CameraWindow::playInPlayer() {
    whenConnected([this] {
        auto go = [this] {
            if (m_pairs.isEmpty()) {
                QMessageBox::information(this, tr("Recordings"), tr("There are no recordings on the camera's card."));
                return;
            }
            // whole card, oldest first, so previous / next clip work in the player
            QList<Pair> all = m_pairs;
            std::sort(all.begin(), all.end(), [](const Pair &a, const Pair &b) { return a.start < b.start; });
            QList<Pair> sel = selectedPairs();
            QDateTime want = sel.isEmpty() ? all.last().start : sel.first().start;
            QList<CamRecording> recs;
            int start = 0;
            for (const Pair &p : all) {
                CamRecording r;
                r.start = p.start;
                const CamFile &main = p.hasFront ? p.front : p.rear;
                r.front = m_cam->fileUrl(main.path);
                r.frontSize = main.size;
                if (p.hasFront && p.hasRear) { r.rear = m_cam->fileUrl(p.rear.path); r.rearSize = p.rear.size; }
                if (p.start == want) start = int(recs.size());
                recs.append(r);
            }
            emit playRecordings(recs, start);
        };
        if (m_filesLoaded) { go(); return; }
        m_afterFiles = go;
        showPage(Files);
    });
}

void CameraWindow::downloadSelected(bool openAfter) {
    QList<Pair> sel = selectedPairs();
    if (sel.isEmpty() || m_dlReply) return;
    QString start = QSettings().value("downloadDir",
        QStandardPaths::writableLocation(QStandardPaths::MoviesLocation) + QStringLiteral("/DashGPS")).toString();
    QString dir = start;
    if (openAfter) {
        // like the official app: straight into the download folder, no questions
        QDir().mkpath(dir);
    } else {
        QDir().mkpath(start);
        dir = QFileDialog::getExistingDirectory(this, tr("Save recordings to"), start);
        if (dir.isEmpty()) return;
        QSettings().setValue("downloadDir", dir);
    }
    m_dlDir = dir;
    m_dlOpenAfter = openAfter;
    m_dlQueue.clear();
    m_dlDone.clear();
    m_dlTotal = m_dlBytes = 0;
    for (auto &p : sel) {
        for (const CamFile *f : {p.hasFront ? &p.front : nullptr, p.hasRear ? &p.rear : nullptr}) {
            if (!f) continue;
            QFileInfo local(QDir(dir).filePath(f->name));
            // already there (listing sizes are rounded, so allow a little difference)
            if (local.exists() && qAbs(local.size() - f->size) < 64 * 1024) { m_dlDone << local.absoluteFilePath(); continue; }
            m_dlQueue << *f;
            m_dlTotal += f->size;
        }
    }
    m_fileProgress->setRange(0, 1000);
    m_fileProgress->setValue(0);
    m_fileProgress->show();
    m_mapBtn->setEnabled(false);
    m_downloadBtn->setEnabled(false);
    m_deleteBtn->setEnabled(false);
    if (m_dlOpenAfter) emit downloadStarted();
    startNextDownload();
}

void CameraWindow::startNextDownload() {
    if (m_dlQueue.isEmpty()) {
        m_fileProgress->hide();
        selectionChanged();
        m_statusLbl->setText(tr("Download finished: %n file(s) in %1.", nullptr, m_dlDone.size()).arg(m_dlDir));
        if (m_dlOpenAfter && !m_dlDone.isEmpty()) emit openDownloaded(m_dlDone);
        return;
    }
    CamFile f = m_dlQueue.takeFirst();
    m_dlFile = new QSaveFile(QDir(m_dlDir).filePath(f.name), this);
    if (!m_dlFile->open(QIODevice::WriteOnly)) {
        QMessageBox::warning(this, tr("Download"), tr("Cannot write to %1.").arg(m_dlDir));
        delete m_dlFile;
        m_dlFile = nullptr;
        m_dlQueue.clear();
        m_fileProgress->hide();
        return;
    }
    QNetworkRequest req(m_cam->fileUrl(f.path));
    req.setTransferTimeout(20000);
    m_dlReply = m_dlNet->get(req);
    qint64 before = m_dlBytes;
    auto *bar = m_fileProgress;
    QString name = f.name;
    connect(m_dlReply, &QNetworkReply::readyRead, this, [this] { m_dlFile->write(m_dlReply->readAll()); });
    connect(m_dlReply, &QNetworkReply::downloadProgress, this, [this, before, bar, name](qint64 got, qint64) {
        m_dlBytes = before + got;
        int permille = m_dlTotal ? int(1000 * m_dlBytes / m_dlTotal) : 0;
        QString text = tr("Downloading %1 … %2 of %3").arg(name, fmtBytes(m_dlBytes), fmtBytes(m_dlTotal));
        bar->setValue(permille);
        bar->setFormat(text);
        if (m_dlOpenAfter) emit downloadProgress(permille, tr("%1 of %2").arg(fmtBytes(m_dlBytes), fmtBytes(m_dlTotal)));
    });
    connect(m_dlReply, &QNetworkReply::finished, this, [this] {
        QNetworkReply *r = m_dlReply;
        r->deleteLater();
        m_dlReply = nullptr;
        m_dlFile->write(r->readAll());
        bool ok = r->error() == QNetworkReply::NoError && m_dlFile->commit();
        QString path = m_dlFile->fileName();
        delete m_dlFile;
        m_dlFile = nullptr;
        if (!ok) {
            m_fileProgress->hide();
            m_dlQueue.clear();
            selectionChanged();
            if (m_dlOpenAfter) emit downloadFailed();
            QMessageBox::warning(this, tr("Download"), tr("Downloading %1 failed: %2").arg(QFileInfo(path).fileName(), r->errorString()));
            return;
        }
        m_dlDone << path;
        startNextDownload();
    });
}

void CameraWindow::deleteSelected() {
    QList<Pair> sel = selectedPairs();
    if (sel.isEmpty()) return;
    if (QMessageBox::question(this, tr("Delete recordings"),
            tr("Delete %n recording(s) from the camera's card? This cannot be undone.", nullptr, sel.size()),
            QMessageBox::Yes | QMessageBox::Cancel, QMessageBox::Cancel) != QMessageBox::Yes)
        return;
    auto files = std::make_shared<QStringList>();
    for (auto &p : sel) {
        if (p.hasFront) *files << p.front.path;
        if (p.hasRear) *files << p.rear.path;
    }
    auto failed = std::make_shared<int>(0);
    auto total = files->size();
    auto next = std::make_shared<std::function<void()>>();
    *next = [this, files, failed, total, next] {
        if (files->isEmpty()) {
            *next = nullptr;
            m_statusLbl->setText(tr("Deleted %1 of %2 file(s).").arg(total - *failed).arg(total));
            if (*failed) QMessageBox::warning(this, tr("Delete"), tr("The camera refused to delete %n file(s). "
                                              "It may need to stop recording first.", nullptr, *failed));
            loadFiles();
            return;
        }
        QString path = files->takeFirst();
        m_cam->command(4003, {{QStringLiteral("str"), cardPath(path)}}, [failed, next](const CamReply &r) {
            if (!r.ok) ++*failed;
            (*next)();
        });
    };
    (*next)();
}

// ---- settings ----

void CameraWindow::loadSettings() {
    m_cam->fetchMenu([this](bool ok, const QList<CamMenuItem> &menu) {
        if (!ok) { m_settingsMsg->setText(tr("Could not read the settings from the camera.")); return; }
        m_cam->fetchStatus([this, menu](bool, const QMap<int, int> &st) {
            while (m_settingsForm->rowCount()) m_settingsForm->removeRow(0);
            for (const CamMenuItem &item : menu) {
                auto *combo = new QComboBox;
                for (auto &[index, label] : item.options) combo->addItem(friendlyOption(label), index);
                int cur = combo->findData(st.value(item.cmd, -1));
                combo->setCurrentIndex(cur);
                int cmd = item.cmd;
                connect(combo, &QComboBox::activated, this, [this, combo, cmd](int i) {
                    combo->setEnabled(false);
                    m_cam->setSetting(cmd, combo->itemData(i).toInt(), [this, combo](const CamReply &r) {
                        combo->setEnabled(true);
                        report(r, tr("Setting saved."));
                    });
                });
                m_settingsForm->addRow(friendlySetting(item.name) + QLatin1Char(':'), combo);
            }
        });
    });
}

// ---- device ----

void CameraWindow::loadDevice() {
    while (m_deviceForm->rowCount()) m_deviceForm->removeRow(0);
    auto row = [this](const QString &label) {
        auto *v = new QLabel(QStringLiteral("…"));
        v->setTextInteractionFlags(Qt::TextSelectableByMouse);
        m_deviceForm->addRow(label, v);
        return QPointer<QLabel>(v);
    };
    auto fw = row(tr("Firmware:")), card = row(tr("SD card:")), free = row(tr("Free space:")), ssid = row(tr("Wi-Fi name:"));
    m_cam->command(3012, {}, [fw](const CamReply &r) { if (fw) fw->setText(r.ok ? r.string : QStringLiteral("–")); });
    m_cam->command(3024, {}, [card](const CamReply &r) {
        if (card) card->setText(!r.ok ? QStringLiteral("–") : r.value == QLatin1String("1") ? tr("Inserted") : tr("No card / card error"));
    });
    m_cam->command(3017, {}, [free](const CamReply &r) {
        if (!free) return;
        qint64 total = 0;
        int i = r.xml.indexOf("<Value2>");
        if (i >= 0) total = r.xml.mid(i + 8, r.xml.indexOf('<', i + 8) - i - 8).toLongLong();
        qint64 f = r.value.toLongLong();
        free->setText(!r.ok ? QStringLiteral("–") : total ? tr("%1 of %2").arg(fmtBytes(f), fmtBytes(total)) : fmtBytes(f));
    });
    m_cam->command(3029, {}, [ssid](const CamReply &r) {
        if (!ssid) return;
        int a = r.xml.indexOf("<SSID>"), b = r.xml.indexOf("</SSID>");
        ssid->setText(a >= 0 && b > a ? QString::fromUtf8(r.xml.mid(a + 6, b - a - 6)) : QStringLiteral("–"));
    });
}

void CameraWindow::changeWifi() {
    whenConnected([this] {
        QDialog d(this);
        d.setWindowTitle(tr("Change Wi-Fi name and password"));
        auto *name = new QLineEdit, *pass = new QLineEdit;
        name->setMaxLength(32);
        pass->setMaxLength(63);
        pass->setPlaceholderText(tr("at least 8 characters"));
        m_cam->command(3029, {}, [name](const CamReply &r) {
            int a = r.xml.indexOf("<SSID>"), b = r.xml.indexOf("</SSID>");
            if (a >= 0 && b > a && name->text().isEmpty()) name->setText(QString::fromUtf8(r.xml.mid(a + 6, b - a - 6)));
        });
        auto *form = new QFormLayout(&d);
        form->addRow(new QLabel(tr("After the change the camera restarts its Wi-Fi. Connect this computer "
                                   "to the new network and use the new password.")));
        form->addRow(tr("Network name:"), name);
        form->addRow(tr("Password:"), pass);
        auto *bb = new QDialogButtonBox(QDialogButtonBox::Ok | QDialogButtonBox::Cancel);
        form->addRow(bb);
        connect(bb, &QDialogButtonBox::accepted, &d, [&] {
            QString n = name->text().trimmed(), p = pass->text();
            QRegularExpression ok(QStringLiteral("^[A-Za-z0-9_\\-.]+$"));
            if (n.isEmpty() || !ok.match(n).hasMatch()) {
                QMessageBox::warning(&d, d.windowTitle(), tr("Use only letters, digits, '-', '_' and '.' in the name."));
                return;
            }
            if (!p.isEmpty() && (p.size() < 8 || !ok.match(p).hasMatch())) {
                QMessageBox::warning(&d, d.windowTitle(), tr("The password needs at least 8 characters (letters, digits, '-', '_', '.')."));
                return;
            }
            d.accept();
        });
        connect(bb, &QDialogButtonBox::rejected, &d, &QDialog::reject);
        if (d.exec() != QDialog::Accepted) return;
        QString n = name->text().trimmed(), p = pass->text();
        m_cam->command(3003, {{QStringLiteral("str"), n}}, [this, p](const CamReply &r) {
            if (!r.ok) { report(r, QString()); return; }
            auto restart = [this] {
                m_cam->command(3018, {}, [](const CamReply &) {});
                m_statusLbl->setText(tr("Wi-Fi changed. Connect this computer to the new network."));
            };
            if (p.isEmpty()) { restart(); return; }
            m_cam->command(3004, {{QStringLiteral("str"), p}}, [this, restart](const CamReply &r2) {
                if (!r2.ok) { report(r2, QString()); return; }
                restart();
            });
        });
    });
}

bool CameraWindow::confirmDanger(const QString &title, const QString &text, const QString &word) {
    bool ok = false;
    QString typed = QInputDialog::getText(this, title, text + QStringLiteral("\n\n") + tr("Type %1 to confirm:").arg(word),
                                          QLineEdit::Normal, QString(), &ok);
    return ok && typed.trimmed().compare(word, Qt::CaseInsensitive) == 0;
}

void CameraWindow::formatCard() {
    whenConnected([this] {
        if (!confirmDanger(tr("Format SD card"),
                           tr("This erases ALL recordings on the camera's card, including protected ones."), tr("FORMAT")))
            return;
        m_statusLbl->setText(tr("Formatting the card…"));
        m_cam->command(3010, {{QStringLiteral("par"), QStringLiteral("1")}}, [this](const CamReply &r) {
            report(r, tr("The card was formatted."));
            m_filesLoaded = false;
            m_pairs.clear();
            fillFileList();
        });
    });
}

void CameraWindow::factoryReset() {
    whenConnected([this] {
        if (!confirmDanger(tr("Factory reset"),
                           tr("This sets all camera settings back to factory defaults, including the Wi-Fi name and password. "
                              "Recordings stay on the card."), tr("RESET")))
            return;
        m_cam->command(3011, {}, [this](const CamReply &r) {
            report(r, tr("The camera was reset. It may restart its Wi-Fi with the default name and password."));
        });
    });
}

// ---- firmware ----

void CameraWindow::checkFirmware() {
    whenConnected([this] {
        m_statusLbl->setText(tr("Asking the camera for its model and firmware…"));
        m_cam->fetchFirmwareInfo([this](bool ok, const FirmwareInfo &info) {
            if (!ok) {
                m_statusLbl->clear();
                QMessageBox::warning(this, tr("Firmware update"), tr("This camera does not support firmware updates over Wi-Fi."));
                return;
            }
            m_statusLbl->setText(tr("Checking RedTiger's update server…"));
            m_cam->checkFirmwareOnline(info, [this, info](const FirmwareOffer &f) {
                m_statusLbl->clear();
                if (!f.error.isEmpty()) { QMessageBox::warning(this, tr("Firmware update"), f.error); return; }
                if (f.status != 1 || f.url.isEmpty()) {
                    QMessageBox::information(this, tr("Firmware update"),
                        tr("No update available for your %1.\n\nInstalled firmware: %2").arg(info.model, info.firmware));
                    return;
                }
                QString text = tr("A firmware update is available for your %1.\n\nInstalled: %2\nNew: %3\nSize: %4")
                                   .arg(info.model, info.otaVersion.isEmpty() ? info.firmware : info.otaVersion,
                                        f.version.isEmpty() ? tr("unknown") : f.version, f.size ? fmtBytes(f.size) : tr("unknown"));
                if (!f.desc.isEmpty()) text += QStringLiteral("\n\n") + f.desc;
                text += QStringLiteral("\n\n") + tr("Download and install it now?");
                if (QMessageBox::question(this, tr("Firmware update"), text) != QMessageBox::Yes) return;

                auto *dlg = new QProgressDialog(tr("Downloading firmware…"), tr("Cancel"), 0, 100, this);
                dlg->setWindowModality(Qt::WindowModal);
                dlg->setMinimumDuration(0);
                QNetworkReply *r = m_cam->downloadFirmware(QUrl(f.url));
                connect(dlg, &QProgressDialog::canceled, r, &QNetworkReply::abort);
                connect(r, &QNetworkReply::downloadProgress, dlg, [dlg](qint64 got, qint64 total) {
                    if (total > 0) dlg->setValue(int(100 * got / total));
                });
                connect(r, &QNetworkReply::finished, this, [this, r, dlg, f] {
                    r->deleteLater();
                    dlg->deleteLater();
                    if (r->error() != QNetworkReply::NoError) {
                        if (r->error() != QNetworkReply::OperationCanceledError)
                            QMessageBox::warning(this, tr("Firmware update"), tr("Download failed: %1").arg(r->errorString()));
                        return;
                    }
                    QByteArray data = r->readAll();
                    QString md5 = QString::fromLatin1(QCryptographicHash::hash(data, QCryptographicHash::Md5).toHex());
                    if ((!f.md5.isEmpty() && md5 != f.md5) || (f.size && data.size() != f.size)) {
                        QMessageBox::warning(this, tr("Firmware update"),
                            tr("The downloaded file is damaged (checksum does not match). Nothing was installed."));
                        return;
                    }
                    installFirmware(data, f.version, QString());
                });
            });
        });
    });
}

void CameraWindow::installFirmwareFile() {
    whenConnected([this] {
        QString path = QFileDialog::getOpenFileName(this, tr("Choose firmware file"), QString(), tr("Firmware (*.bin *.BIN)"));
        if (path.isEmpty()) return;
        QFile f(path);
        if (!f.open(QIODevice::ReadOnly)) { QMessageBox::warning(this, tr("Firmware"), tr("Cannot read %1.").arg(path)); return; }
        QByteArray data = f.readAll();
        installFirmware(data, QFileInfo(path).fileName(), QFileInfo(path).fileName());
    });
}

void CameraWindow::installFirmware(const QByteArray &data, const QString &label, const QString &fileName) {
    if (data.size() < 512 * 1024 || data.size() > 256 * 1024 * 1024) {
        QMessageBox::warning(this, tr("Firmware"), tr("This does not look like a camera firmware file (%1).").arg(fmtBytes(data.size())));
        return;
    }
    m_cam->fetchFirmwareInfo([this, data, label, fileName](bool ok, const FirmwareInfo &info) {
        if (!ok) {
            QMessageBox::warning(this, tr("Firmware"), tr("This camera does not support firmware updates over Wi-Fi."));
            return;
        }
        // Novatek firmware files are named per model (FWxxxxxA.bin); a different
        // name usually means the file is for another camera.
        if (!fileName.isEmpty() && fileName.compare(info.targetName, Qt::CaseInsensitive) != 0) {
            if (!confirmDanger(tr("Firmware for another camera?"),
                    tr("Your camera expects a file named %1, but you chose %2. Firmware for another model can make the "
                       "camera unusable.").arg(info.targetName, fileName), tr("INSTALL")))
                return;
        }
        if (QMessageBox::warning(this, tr("Install firmware"),
                tr("Install firmware %1 on your %2?\n\n"
                   "Recording stops. Keep the camera powered until it has restarted on its own, this can take a few minutes. "
                   "Losing power during the update can make the camera unusable.").arg(label, info.model),
                QMessageBox::Yes | QMessageBox::Cancel, QMessageBox::Cancel) != QMessageBox::Yes)
            return;

        auto *dlg = new QProgressDialog(tr("Copying firmware to the camera…"), QString(), 0, 100, this);
        dlg->setWindowModality(Qt::WindowModal);
        dlg->setMinimumDuration(0);
        dlg->setValue(0);
        m_cam->setRecording(false, [this, data, info, dlg](const CamReply &) {
            QNetworkReply *r = m_cam->uploadFirmware(info, data);
            connect(r, &QNetworkReply::uploadProgress, dlg, [dlg](qint64 sent, qint64 total) {
                if (total > 0) dlg->setValue(int(100 * sent / total));
            });
            connect(r, &QNetworkReply::finished, this, [this, r, dlg] {
                r->deleteLater();
                dlg->deleteLater();
                if (r->error() != QNetworkReply::NoError) {
                    QMessageBox::warning(this, tr("Firmware"), tr("Copying the firmware to the camera failed: %1\n\n"
                                                                  "Nothing was installed.").arg(r->errorString()));
                    m_cam->setRecording(true);
                    return;
                }
                m_cam->startFirmwareUpdate([this](const CamReply &r2) {
                    if (!r2.ok) {
                        report(r2, QString());
                        return;
                    }
                    QMessageBox::information(this, tr("Firmware"),
                        tr("The camera is updating now and will restart by itself. Keep it powered.\n\n"
                           "Afterwards connect to its Wi-Fi again."));
                });
            });
        });
    });
}

void CameraWindow::closeEvent(QCloseEvent *e) {
    if (m_dlReply && QMessageBox::question(this, tr("Download running"), tr("Stop the download and close?"))
                         != QMessageBox::Yes) {
        e->ignore();
        return;
    }
    if (m_dlReply) m_dlReply->abort();
    if (m_dlOpenAfter) emit downloadFailed();
    m_live->stop();
    m_cam->disconnectFromCam();
    m_stack->setCurrentIndex(0);
    m_pending.clear();
    e->accept();
}
