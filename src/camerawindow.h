// Window for a dashcam connected over Wi-Fi: live view, files on the card,
// settings and device functions. Opened from the Features menu.
#pragma once

#include "camclient.h"

#include <QHash>
#include <QPointer>
#include <QWidget>

#include <memory>

class QComboBox;
class QFormLayout;
class QLabel;
class QNetworkAccessManager;
class QNetworkReply;
class QProgressBar;
class QPushButton;
class QSaveFile;
class QStackedWidget;
class QTabWidget;
class QTreeWidget;
class MapWidget;
class MjpegView;

// One recording on the camera, front and/or rear file, for the player.
struct CamRecording {
    QDateTime start;
    QUrl front, rear;          // rear may be empty
    qint64 frontSize = 0, rearSize = 0;
};

class CameraWindow : public QWidget {
    Q_OBJECT
public:
    enum Page { Live, Files, Settings, Device };

    explicit CameraWindow(QWidget *parent = nullptr);
    ~CameraWindow() override;

    CamClient *client() const { return m_cam; }
    void setMapDark(bool dark);
    void showPage(Page p);
    // Runs fn once the camera is connected (connects first if needed).
    void whenConnected(std::function<void()> fn);

    void toggleRecording();
    void takePhoto();
    void syncClock();
    void changeWifi();
    void formatCard();
    void factoryReset();
    void checkFirmware();
    // Opens the camera's recordings in the main player (streamed).
    void playInPlayer();
    void installFirmwareFile();

signals:
    // Downloaded files, to open in the player.
    void openDownloaded(const QStringList &paths);
    // All recordings on the card (oldest first) and which one to start with.
    void playRecordings(const QList<CamRecording> &recs, int start);
    // "Download & show map": progress for the player's waiting screen.
    void downloadStarted();
    void downloadProgress(int permille, const QString &text);
    void downloadFailed();

protected:
    void closeEvent(QCloseEvent *) override;

private:
    struct Pair {  // one recording: front and rear file with the same start time
        QDateTime start;
        CamFile front, rear;
        bool hasFront = false, hasRear = false;
    };

    QWidget *buildConnectPage();
    QWidget *buildLive();
    QWidget *buildFiles();
    QWidget *buildSettings();
    QWidget *buildDevice();
    void tryConnect();
    void onConnected();
    void onDisconnected();
    void pageChanged(int index);
    void loadFiles();
    void fillFileList();
    void selectionChanged();
    void downloadSelected(bool openAfter);
    void deleteSelected();
    void startNextDownload();
    void loadSettings();
    void loadDevice();
    void setRecordingUi(bool on);
    QList<Pair> selectedPairs() const;
    bool confirmDanger(const QString &title, const QString &text, const QString &word);
    void report(const CamReply &r, const QString &success);
    void installFirmware(const QByteArray &data, const QString &label, const QString &fileName);

    CamClient *m_cam;
    QStackedWidget *m_stack;     // connect page / tabs
    QTabWidget *m_tabs;
    QLabel *m_connectMsg = nullptr;
    QPushButton *m_connectBtn = nullptr;
    QLabel *m_statusLbl = nullptr;
    QList<std::function<void()>> m_pending;

    // live
    MjpegView *m_live = nullptr;
    MapWidget *m_liveMap = nullptr;
    QLabel *m_noGpsLbl = nullptr;
    QLabel *m_recLbl = nullptr, *m_liveSpeed = nullptr, *m_liveInfo = nullptr, *m_liveG = nullptr;
    QPushButton *m_recBtn = nullptr;
    bool m_recording = false;

    // files
    QTreeWidget *m_fileTree = nullptr;
    QLabel *m_fileInfo = nullptr;
    QPushButton *m_playBtn = nullptr, *m_mapBtn = nullptr, *m_downloadBtn = nullptr, *m_deleteBtn = nullptr, *m_refreshBtn = nullptr;
    QProgressBar *m_fileProgress = nullptr;
    QList<Pair> m_pairs;
    bool m_filesLoaded = false, m_filesLoading = false;
    std::function<void()> m_afterFiles;   // run once the list is loaded

    // downloads
    QNetworkAccessManager *m_dlNet;
    QList<CamFile> m_dlQueue;
    QStringList m_dlDone;
    QString m_dlDir;
    bool m_dlOpenAfter = false;
    QPointer<QNetworkReply> m_dlReply;
    QSaveFile *m_dlFile = nullptr;
    qint64 m_dlTotal = 0, m_dlBytes = 0;

    // settings / device
    QFormLayout *m_settingsForm = nullptr;
    QWidget *m_settingsBox = nullptr;
    QLabel *m_settingsMsg = nullptr;
    QFormLayout *m_deviceForm = nullptr;
};
