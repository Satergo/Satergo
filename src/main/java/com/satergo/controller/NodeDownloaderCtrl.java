package com.satergo.controller;

import com.satergo.*;
import com.satergo.node.EmbeddedNode;
import com.satergo.node.EmbeddedNodeInfo;
import com.satergo.extra.DownloadTask;
import com.satergo.extra.SimpleTask;
import javafx.event.ActionEvent;
import javafx.fxml.FXML;
import javafx.fxml.Initializable;
import javafx.scene.Parent;
import javafx.scene.control.*;
import javafx.stage.DirectoryChooser;
import org.ergoplatform.appkit.NetworkType;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.util.ResourceBundle;

public class NodeDownloaderCtrl implements SetupPage.WithoutExtra, Initializable {
	private Utils.NodeVersion version;

	@FXML private Parent root;
	@FXML private Label title;
	@FXML private ProgressBar progressBar;
	@FXML private Label nodeVersion;
	@FXML private Button selectCustomDirectory, download, continueSetup;
	@FXML private Label directoryPath;
	@FXML private ComboBox<NetworkType> networkType;

	private final boolean nipopow, utxoSetSnapshot;
	private final String titleText;

	public NodeDownloaderCtrl(String title, boolean nipopow, boolean utxoSetSnapshot) {
		this.titleText = title;
		this.nipopow = nipopow;
		this.utxoSetSnapshot = utxoSetSnapshot;
	}

	/** full node */
	public NodeDownloaderCtrl() {
		this.nipopow = false;
		this.utxoSetSnapshot = false;
		this.titleText = null;
	}

	private File nodeDirectory;
	private File nodeJar;

	@FXML
	public void selectDirectory(ActionEvent e) {
		DirectoryChooser directoryChooser = new DirectoryChooser();
		directoryChooser.setTitle(Main.lang("nodeDirectory"));
		File nodeDirectory = directoryChooser.showDialog(Main.get().stage());
		if (nodeDirectory == null) return;
		File[] fileList = nodeDirectory.listFiles();
		if (fileList != null && fileList.length != 0) {
			Utils.alert(Alert.AlertType.ERROR, Main.lang("directoryNotEmpty"));
			return;
		}
		this.nodeDirectory = nodeDirectory;
		directoryPath.setText(Main.lang("current_s").formatted(nodeDirectory.getAbsolutePath()));
	}

	@FXML
	public void download(ActionEvent e) {
		if (nodeDirectory == null) {
			Utils.alert(Alert.AlertType.ERROR, Main.lang("noDirectorySelected"));
			return;
		}
		if (nodeDirectory.equals(new File("node")) && !nodeDirectory.exists())
			nodeDirectory.mkdir();
		try {
			File file = new File(nodeDirectory, version.fileName());
			if (!file.exists()) {
				DownloadTask downloadTask = new DownloadTask(
						HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build(),
						Utils.httpRequestBuilder().uri(version.uri()).build(),
						new FileOutputStream(new File(nodeDirectory, version.fileName()))
				);
				progressBar.progressProperty().bind(downloadTask.progressProperty());
				downloadTask.setOnSucceeded(se -> {
					nodeJar = file;
					continueSetup.setDisable(false);
				});
				download.setDisable(true);
				selectCustomDirectory.setDisable(true);
				new Thread(downloadTask).start();
			} else {
				nodeJar = file;
				download.setDisable(true);
				selectCustomDirectory.setDisable(true);
				continueSetup.setDisable(false);
			}
		} catch (IOException ex) {
			throw new RuntimeException(ex);
		}
	}

	@FXML
	public void continueSetup(ActionEvent e) {
		if (Main.node != null && Main.node.isRunning()) return;
		Main.programData().blockchainNodeKind.set((nipopow || utxoSetSnapshot) ? ProgramData.NodeKind.EMBEDDED_LIGHT_NODE : ProgramData.NodeKind.EMBEDDED_FULL_NODE);
		EmbeddedNodeInfo info = new EmbeddedNodeInfo(networkType.getValue(), nodeJar.getName(), EmbeddedNode.DEFAULT_LOG_LEVEL, "ergo.conf");
		Main.programData().embeddedNodeInfo.set(nodeDirectory.toPath().resolve(EmbeddedNodeInfo.FILE_NAME));
		try {
			Files.writeString(Main.programData().embeddedNodeInfo.get(), info.toJson());
		} catch (IOException ex) {
			throw new RuntimeException(ex);
		}
		Main.node = Main.get().nodeFromInfo();
		Main.programData().nodeAddress.set(Main.node.localApiHttpAddress());
		Main.node.firstTimeSetup(nipopow, utxoSetSnapshot);
		Main.get().displaySetupPage(Load.<WalletSetupCtrl>fxmlController("/setup-page/wallet.fxml"));
	}

	@Override
	public void initialize(URL location, ResourceBundle resources) {
		if (titleText != null) title.setText(titleText);
		networkType.getItems().addAll(NetworkType.values());
		networkType.setValue(NetworkType.MAINNET);
		networkType.valueProperty().bindBidirectional(Main.programData().nodeNetworkType);
		new SimpleTask<>(Utils::fetchLatestNodeVersion)
				.onSuccess(v -> {
					version = v;
					nodeVersion.setText(v.version());
					download.setDisable(false);
				}).newThread();
	}

	@Override
	public Parent content() {
		return root;
	}
}
