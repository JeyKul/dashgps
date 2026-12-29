#pragma once

#include "gpsparser.h"

#include <QDateTime>
#include <QHash>
#include <QMainWindow>
#include <QMutex>
#include <QPointer>
#include <QSet>
#include <QThread>
#include <QThreadPool>

#include <memory>

class QAction;
class QActionGroup;
class QLabel;
class QMediaPlayer;
class QProgressBar;
class QSlider;
class QStackedWidget;
class QToolButton;
class QTreeWidget;
class QVideoWidget;
class CameraWindow;
class MapWidget;
class StereoAudio;
class VideoArea;

struct CamRecording;

struct Clip {
    QString front;       // main video (front camera, or the only one); URL if remote
    QString rear;        // optional matching rear video
    QDateTime start;     // from filename, local time of camera
    QString title;
    bool remote = false; // streamed from the camera over Wi-Fi
};

class MainWindow : public QMainWindow {
    Q_OBJECT
public:
    explicit MainWindow(QWidget *parent = nullptr);
    void openPaths(const QStringList &paths);
    // Recordings on a Wi-Fi camera, streamed; the route is fetched per clip.
    void openRecordings(const QList<CamRecording> &recs, int start);
    void play();
    // Copies the clips (front + rear files) into dir. Returns number of files copied.
    int saveClips(const QList<int> &clips, const QString &dir);

protected:
    bool eventFilter(QObject *obj, QEvent *ev) override;
    void closeEvent(QCloseEvent *) override;
    void changeEvent(QEvent *) override;

private:
    void buildActions();
    void buildUi();
    QWidget *buildEmptyPage();
    QWidget *buildPreparingPage();
    void showClips(const QList<Clip> &clips, int start);
    void requestRemoteTrack(int clip);
    void showPreparing(int permille, const QString &detail);
    QWidget *buildTransport();
    QWidget *buildInfoPanel();
    void openFolderDialog();
    void openFilesDialog();
    void exportDialog();
    void loadClip(int index, qint64 startMs = 0);
    void updateFromPosition(qint64 ms);
    void updateMapTracks();
    void updateViewMode();
    void updateVolumeIcon();
    void applyTextSize(int percent);
    void applyMapTheme();
    CameraWindow *camera();
    void startBackgroundParsing();
    void parseProgress(int done, int total);
    QList<int> chooseClips(const QString &title, const QString &question);
    void saveVideosDialog();
    void seekBy(qint64 deltaMs);
    void setRate(double r);
    std::shared_ptr<const dashgps::Track> trackFor(int clip);
    QString fmtSpeed(double kmh) const;

    QList<Clip> m_clips;
    int m_current = -1;
    QHash<int, std::shared_ptr<const dashgps::Track>> m_tracks;
    QMutex m_trackLock;
    int m_parseGeneration = 0;
    QPointer<QThread> m_parser;
    QThreadPool *m_remotePool = nullptr;  // one at a time, the camera copes badly with parallel requests
    QSet<int> m_remotePending;
    QLabel *m_prepDetail = nullptr;
    QProgressBar *m_prepBar = nullptr;

    QMediaPlayer *m_player = nullptr, *m_rearPlayer = nullptr;
    StereoAudio *m_audio = nullptr;
    VideoArea *m_videoArea = nullptr;
    QVideoWidget *m_video = nullptr, *m_rearVideo = nullptr;
    QStackedWidget *m_centerStack = nullptr;
    MapWidget *m_map = nullptr;
    CameraWindow *m_camera = nullptr;
    QTreeWidget *m_list = nullptr;
    QSlider *m_slider = nullptr, *m_volume = nullptr;
    QToolButton *m_playBtn = nullptr, *m_muteBtn = nullptr, *m_rateBtn = nullptr;
    QLabel *m_timeLbl = nullptr, *m_speedLbl = nullptr, *m_unitLbl = nullptr, *m_infoLbl = nullptr,
           *m_clockLbl = nullptr, *m_dateLbl = nullptr;
    QWidget *m_transport = nullptr;
    QProgressBar *m_progress = nullptr;

    QAction *m_actOpenFolder = nullptr, *m_actOpenFiles = nullptr, *m_actExport = nullptr, *m_actSave = nullptr;
    QAction *m_actFollow = nullptr, *m_actFit = nullptr, *m_actMph = nullptr;
    QAction *m_actPlay = nullptr, *m_actMute = nullptr;
    QActionGroup *m_camGroup = nullptr, *m_themeGroup = nullptr, *m_sizeGroup = nullptr;
    double m_rate = 1.0;
    bool m_sliderDown = false;
    qreal m_baseFontPt = 0;
};
