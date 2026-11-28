package com.satergo.controller;

import com.satergo.*;
import com.satergo.ergo.ErgoInterface;
import com.satergo.extra.SimpleTask;
import com.satergo.extra.dialog.MoveStyle;
import com.satergo.extra.dialog.SatPromptDialog;
import com.satergo.extra.dialog.SatVoidDialog;
import info.debatty.java.stringsimilarity.NormalizedLevenshtein;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.event.ActionEvent;
import javafx.fxml.FXML;
import javafx.fxml.Initializable;
import javafx.scene.Parent;
import javafx.scene.control.*;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Screen;
import org.ergoplatform.appkit.Address;
import org.ergoplatform.appkit.Mnemonic;
import org.ergoplatform.explorer.client.DefaultApi;
import org.ergoplatform.sdk.SecretString;
import org.ergoplatform.wallet.mnemonic.WordList;
import retrofit2.Retrofit;
import retrofit2.converter.gson.GsonConverterFactory;
import scala.collection.JavaConverters;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.stream.Collectors;

public class RestoreFromSeedCtrl implements SetupPage.WithoutExtra, Initializable {
	private static final Set<Integer> VALID_WORD_COUNTS = Set.of(12, 15, 18, 21, 24);
	@FXML private Parent root;
	@FXML private TextArea seedPhrase;
	@FXML private FlowPane suggestionContainer;
	@FXML private TextField walletName;
	@FXML private PasswordField extendedSeedPassphrase;
	@FXML private PasswordField walletPassword;

	private List<String> allMnemonicWords;

	@Override
	public void initialize(URL location, ResourceBundle resources) {
		WordList wordList = WordList.load("english").get();
		allMnemonicWords = JavaConverters.seqAsJavaList(wordList.words());
		seedPhrase.textProperty().addListener((observable, oldValue, newValue) -> {
			String[] words = newValue.split("\\s", -1);
			if (words.length == 0) return;
			String last = words[words.length - 1];
			suggestionContainer.getChildren().clear();
			suggestionContainer.setVisible(false);
			if (last.length() < 2) return;
			List<String> matches = allMnemonicWords.stream().filter(w -> w.startsWith(last)).sorted(Comparator.comparingInt(String::length)).toList();
			if (!matches.isEmpty()) suggestionContainer.setVisible(true);
			matches.stream().limit(20).forEach(w -> {
				Button button = new Button(w);
				button.setOnAction(e -> {
					int lastWhitespace = -1;
					for (int i = newValue.length() - 1; i >= 0; i--) {
						if (Character.isWhitespace(newValue.charAt(i))) {
							lastWhitespace = i;
							break;
						}
					}
					String textWithoutLastWord = lastWhitespace == -1 ? "" : newValue.substring(0, lastWhitespace);
					if (textWithoutLastWord.isEmpty()) seedPhrase.setText(w + " ");
					else seedPhrase.setText(textWithoutLastWord + " " + w + " ");
					seedPhrase.requestFocus();
					seedPhrase.positionCaret(seedPhrase.getText().length());
				});
				suggestionContainer.getChildren().add(button);
			});
			if (matches.size() > 20) suggestionContainer.getChildren().add(new Label(Main.lang("dddAndMore")));
		});
		showExtendedSeedPassphrase.visibleProperty().bind(extendedSeedPassphrase.visibleProperty().not());
		extendedSeedPassphrase.setOnKeyPressed(e -> {
			if (e.getCode() == KeyCode.ESCAPE) {
				root.requestFocus();
				e.consume();
			}
		});
		extendedSeedPassphrase.focusedProperty().addListener((observable, oldValue, newValue) -> {
			if (!newValue && extendedSeedPassphrase.getText().isEmpty())
				extendedSeedPassphrase.setVisible(false);
		});
	}

	private boolean isValidBip39Checksum(String[] words) {
		if (!VALID_WORD_COUNTS.contains(words.length))
			return false;
		int totalBits = words.length * 11;
		int checksumBits = words.length / 3;
		int entropyBits = totalBits - checksumBits;
		byte[] entropy = new byte[entropyBits / 8];
		int actualChecksum = 0;
		int bitIndex = 0;
		for (String word : words) {
			int wordIndex = allMnemonicWords.indexOf(word);
			if (wordIndex < 0)
				return false;
			for (int b = 10; b >= 0; b--) {
				int bit = (wordIndex >>> b) & 1;
				if (bitIndex < entropyBits) {
					entropy[bitIndex / 8] |= (byte) (bit << (7 - (bitIndex % 8)));
				} else {
					actualChecksum = (actualChecksum << 1) | bit;
				}
				bitIndex++;
			}
		}
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(entropy);
			int expectedChecksum = (hash[0] & 0xFF) >>> (8 - checksumBits);
			return actualChecksum == expectedChecksum;
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static boolean addressHasTransactions(DefaultApi api, Address address) throws IOException {
		var response = api.getApiV1AddressesP1Transactions(address.toString(), 0, 1, true).execute();
		var body = response.body();
		if (!response.isSuccessful() || body == null) {
			throw new IOException("Explorer request failed with HTTP " + response.code());
		}
		return body.getTotal() > 0;
	}

	@FXML
	public void restore(ActionEvent e) {
		String stripped = seedPhrase.getText().strip();
		if (stripped.isEmpty()) {
			Utils.alert(Alert.AlertType.ERROR, Main.lang("invalidSeedWordCount"));
			return;
		}
		String[] words = stripped.split("\\s+");
		if (!SystemProperties.rawSeedPhrase() && !VALID_WORD_COUNTS.contains(words.length)) {
			Utils.alert(Alert.AlertType.ERROR, Main.lang("invalidSeedWordCount"));
			return;
		}
		for (String word : words) {
			if (!allMnemonicWords.contains(word)) {
				NormalizedLevenshtein nl = new NormalizedLevenshtein();
				String similarWords = allMnemonicWords.stream().filter(w -> nl.distance(word, w) <= 0.3).collect(Collectors.joining(", "));
				String contentText = Main.lang("unknownWord_s").formatted(word);
				if (!similarWords.isEmpty()) {
					if (similarWords.indexOf(',') == -1) contentText += "\n" + Main.lang("similarWord_s").formatted(similarWords);
					else contentText += "\n" + Main.lang("similarWords_s").formatted(similarWords);
				}
				Utils.alert(Alert.AlertType.ERROR, contentText);
				return;
			}
		}
		if (!SystemProperties.rawSeedPhrase() && !isValidBip39Checksum(words)) {
			SatPromptDialog<ButtonType> warning = new SatPromptDialog<>();
			Utils.initDialog(warning, root.getScene().getWindow(), MoveStyle.FOLLOW_OWNER);
			warning.setHeaderText(Main.lang("invalidSeedChecksum"));
			ButtonType continueBtn = new ButtonType(Main.lang("continue"), ButtonBar.ButtonData.OK_DONE);
			warning.getDialogPane().getButtonTypes().addAll(continueBtn, ButtonType.CANCEL);
			if (warning.showForResult().orElse(null) != continueBtn)
				return;
		}
		SecretString phrase = SecretString.create(SystemProperties.rawSeedPhrase() ? seedPhrase.getText() : String.join(" ", words));
		Mnemonic mnemonic = Mnemonic.create(phrase, SecretString.create(extendedSeedPassphrase.getText()));

		if (walletName.getText().isBlank()) {
			Utils.alert(Alert.AlertType.ERROR, Main.lang("walletNameRequired"));
			return;
		}
		if (walletPassword.getText().isBlank()) {
			Utils.alert(Alert.AlertType.ERROR, Main.lang("passwordRequired"));
			return;
		}
		Path path = Utils.fileChooserSave(Main.get().stage(), Main.lang("locationToSaveTo"), Utils.getLastWalletDir(), walletName.getText() + "." + Wallet.FILE_EXTENSION, Wallet.extensionFilter());
		if (path == null) return;

		Address masterStandard = Address.createEip3Address(0, Main.programData().nodeNetworkType.get(), mnemonic.getPhrase(), mnemonic.getPassword(), false);
		Address masterNonstandard = Address.createEip3Address(0, Main.programData().nodeNetworkType.get(), mnemonic.getPhrase(), mnemonic.getPassword(), true);

		boolean nonstandardDerivation = false;

		DefaultApi api = new Retrofit.Builder()
				.baseUrl(ErgoInterface.getExplorerUrl(Main.programData().nodeNetworkType.get()))
				.addConverterFactory(GsonConverterFactory.create())
				.build().create(DefaultApi.class);

		if (SystemProperties.alwaysNonstandardDerivation()) {
			nonstandardDerivation = true;
		} else if (!masterStandard.equals(masterNonstandard)) {
			try {
				boolean standardHas = addressHasTransactions(api, masterStandard);
				boolean nonstandardHas = addressHasTransactions(api, masterNonstandard);
				if (standardHas && nonstandardHas) {
					SatPromptDialog<Boolean> prompt = new SatPromptDialog<>();
					Utils.initDialog(prompt, root.getScene().getWindow(), MoveStyle.FOLLOW_OWNER);
					prompt.setHeaderText(Main.lang("differentWalletsFound"));
					Label sAddr0Label = new Label(masterStandard.toString());
					Label nsAddr0Label = new Label(masterNonstandard.toString());
					Utils.addCopyContextMenu(sAddr0Label);
					Utils.addCopyContextMenu(nsAddr0Label);
					prompt.getDialogPane().setContent(new VBox(
							new HBox(new Label(Main.lang("wallet_d_masterAddressC").formatted(1) + " "), sAddr0Label),
							new HBox(new Label(Main.lang("wallet_d_masterAddressC").formatted(2) + " "), nsAddr0Label)
					));
					ButtonType standard = new ButtonType(Main.lang("wallet_d").formatted(1));
					ButtonType nonstandard = new ButtonType(Main.lang("wallet_d").formatted(2));
					prompt.getDialogPane().getButtonTypes().addAll(standard, nonstandard);
					prompt.setResultConverter(t -> {
						if (t == standard) return false;
						if (t == nonstandard) return true;
						return null;
					});
					Boolean isNonstandard = prompt.showForResult().orElse(null);
					if (isNonstandard == null) return;
					nonstandardDerivation = isNonstandard;
				} else if (!standardHas && nonstandardHas) {
					SatVoidDialog info = new SatVoidDialog();
					Utils.initDialog(info, root.getScene().getWindow(), MoveStyle.FOLLOW_OWNER);
					Label label = new Label(Main.lang("nonstandardDerivationNotice"));
					label.setMaxWidth(Screen.getPrimary().getBounds().getWidth() * 0.3);
					label.setWrapText(true);
					info.getDialogPane().setContent(label);
					info.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
					info.show();
					nonstandardDerivation = true;
				} else { // if there are no transactions in the nonstandard one. it does not matter whether the standard one has been used or not.
					nonstandardDerivation = false;
				}
			} catch (IOException ex) {
				Utils.alertUnexpectedException(ex);
				return;
			}
		}

		Wallet wallet = Wallet.create(path, mnemonic, walletName.getText(), walletPassword.getText().toCharArray(), nonstandardDerivation);

		SatVoidDialog loading = new SatVoidDialog();
		Utils.initDialog(loading, Main.get().stage(), MoveStyle.FOLLOW_OWNER);
		loading.setHeaderText(Main.lang("loading..."));
		loading.show();
		SimpleBooleanProperty canBeClosed = new SimpleBooleanProperty(false);
		loading.setOnCloseRequest(event -> {
			if (!canBeClosed.get())
				event.consume();
		});

		// Search public addresses for transactions. If 2 unused addresses are found in a row, the search is stopped.
		new SimpleTask<>(() -> {
			ArrayList<Integer> foundAddresses = new ArrayList<>();
			for (int index = 1, unused = 0;; index++) {
				Address address = wallet.publicAddress(index);
				boolean exists = addressHasTransactions(api, address);
				if (!exists) {
					unused++;
					if (unused == 2) break;
				} else {
					unused = 0;
					foundAddresses.add(index);
				}
			}
			return foundAddresses;
		}).onSuccess(foundAddresses -> {
			canBeClosed.set(true);
			loading.close();
			if (!foundAddresses.isEmpty()) {
				Map<Integer, String> restored = new LinkedHashMap<>();
				for (int foundAddress : foundAddresses) {
					restored.put(foundAddress, Main.lang("restoredAddress_d").formatted(foundAddress));
				}
				wallet.myAddresses.putAll(restored);
			}
			Main.get().setWallet(wallet);
			Main.get().displayWalletPage();
		}).onFail(ex -> {
			canBeClosed.set(true);
			loading.close();
			Utils.alertUnexpectedException(ex);
		}).newThread();
	}

	@FXML private Hyperlink showExtendedSeedPassphrase;

	@FXML
	public void showExtendedSeedPassphrase(ActionEvent actionEvent) {
		extendedSeedPassphrase.setVisible(true);
	}

	@Override
	public Parent content() {
		return root;
	}
}
