package com.satergo.tool;

import com.satergo.*;
import com.satergo.ergo.Balance;
import com.satergo.ergo.ErgoInterface;
import com.satergo.ergo.TokenBalance;
import com.satergo.ergo.TokenSummary;
import com.satergo.extra.SimpleTask;
import com.satergo.extra.dialog.SatPromptDialog;
import com.satergo.keystore.WalletKey;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.text.Text;
import javafx.scene.text.TextAlignment;
import javafx.scene.text.TextFlow;
import javafx.stage.FileChooser;
import org.ergoplatform.appkit.*;
import org.ergoplatform.sdk.ErgoId;
import org.ergoplatform.sdk.ErgoToken;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class AirdropTool implements Tool {
	private final Tile tile;

	public AirdropTool() {
		tile = new Tile(1, 1, name());
		tile.clickable.set(true);
		tile.setOnAction(event -> {
			SatPromptDialog<ButtonType> dialog = new SatPromptDialog<>();
			dialog.initOwner(Main.get().stage());
			Main.get().applySameTheme(dialog.getDialogPane().getScene());
			dialog.setTitle(Main.lang("tool.airdrop"));

			// Instructions
			String instr = Main.lang("airdropFileInstructions");
			int idPos = instr.indexOf("%s");
			String instrStart = instr.substring(0, idPos);
			String instrEnd = instr.substring(idPos + 2);
			TextFlow textFlow = new TextFlow();
			textFlow.setMaxWidth(Main.get().stage().getWidth() * 0.7);
			textFlow.setTextAlignment(TextAlignment.CENTER);
			textFlow.getChildren().add(new Text(instrStart));
			Label ergId = new Label(ErgoInterface.ERG_ID);
			Utils.addCopyContextMenu(ergId);
			textFlow.getChildren().add(ergId);
			textFlow.getChildren().add(new Text(instrEnd));
			dialog.getDialogPane().setContent(textFlow);

			dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
			ButtonType buttonType = dialog.showForResult().orElse(null);
			if (buttonType != ButtonType.OK) return;
			FileChooser fileChooser = new FileChooser();
			fileChooser.setTitle(Main.lang("selectAirdropFile"));
			fileChooser.getExtensionFilters().addAll(new FileChooser.ExtensionFilter(Main.lang("csvOrTsvFile"), "*.csv", "*.tsv"));
			File file = fileChooser.showOpenDialog(tile.getScene().getWindow());
			if (file == null) return;
			try {
				String delimiter;
				if (Pattern.compile("(?i)\\.csv$").matcher(file.toString()).find())
					delimiter = ",";
				else if (Pattern.compile("(?i)\\.tsv$").matcher(file.toString()).find())
					delimiter = "\t";
				else {
					Utils.alert(Alert.AlertType.ERROR, Main.lang("unknownFileType"));
					return;
				}
				List<String> lines = Files.readAllLines(file.toPath());
				createAirdrop(lines, delimiter).handle((airdrop, ex) -> {
					if (ex != null) {
						if (ex instanceof AirdropException e) {
							Utils.alert(Alert.AlertType.ERROR, e.getMessage());
						} else {
							Utils.alertUnexpectedException(ex);
						}
						return null;
					}
					if (airdrop == null) return null;
					SatPromptDialog<ButtonType> summaryDialog = new SatPromptDialog<>();
					summaryDialog.initOwner(Main.get().stage());
					Main.get().applySameTheme(summaryDialog.getDialogPane().getScene());
					summaryDialog.setTitle(Main.lang("tool.airdrop"));
					summaryDialog.getDialogPane().setContent(new Label(Main.lang("summaryOfOutgoing") + "\n\n"
							+ FormatNumber.ergExact(ErgoInterface.toFullErg(airdrop.ergToSpend)) + " ERG\n"
							+ airdrop.tokensToSpend.stream().map(t -> (t.name() == null ? Main.lang("unnamed_parentheses") : t.name()) + " (" + t.id() + "): " + t.fullAmount().toPlainString()).collect(Collectors.joining("\n"))));
					ButtonType send = new ButtonType(Main.lang("send"), ButtonBar.ButtonData.OK_DONE);
					summaryDialog.getDialogPane().getButtonTypes().addAll(send, ButtonType.CANCEL);
					ButtonType t = summaryDialog.showForResult().orElse(null);
					if (t != send) return null;
					SignedTransaction tx = Utils.createErgoClient().execute(ctx -> {
						try {
							return Main.get().getWallet().key().sign(ctx, airdrop.unsignedTx, Main.get().getWallet().myAddresses.keySet(), 0);
						} catch (WalletKey.Failure e) {
							return null;
						}
					});
					if (tx == null) return null;
					new SimpleTask<>(() -> Main.get().getWallet().transact(tx))
							.onSuccess(txId -> {
								if (txId != null) Utils.textDialogWithCopy(Main.lang("transactionId"), txId);
							}).onFail(Utils::alertUnexpectedException)
							.newThread();
					return null;
				});
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		});
	}

	private static class AirdropException extends RuntimeException {
		public AirdropException(String message) {
			super(message);
		}
	}
	private record Airdrop(UnsignedTransaction unsignedTx, long ergToSpend, List<TokenBalance> tokensToSpend) {}
	private static CompletableFuture<Airdrop> createAirdrop(List<String> lines, String delimiter) {
		class Output {
			Long value = null;
			final HashMap<String, Long> tokens = new HashMap<>();
		}
		CompletableFuture<Airdrop> cf = new CompletableFuture<>();
		Utils.createErgoClient().execute(ctx -> {
			Wallet wallet = Main.get().getWallet();
			UnsignedTransactionBuilder txBuilder = ctx.newTxBuilder();
			HashMap<Address, Output> outputMap = new LinkedHashMap<>();
			HashMap<String, TokenSummary> tokenInfo = new HashMap<>();
			HashMap<String, Long> tokensSpent = new HashMap<>();
			ArrayList<OutBox> outBoxes = new ArrayList<>();
			NetworkType networkType = Main.programData().nodeNetworkType.get();
			Balance lastBalance = wallet.lastKnownBalance.get();
			for (String line : lines) {
				if (line.isBlank()) continue;
				String[] parts = line.split(delimiter);
				if (parts.length != 3) {
					cf.completeExceptionally(new AirdropException(Main.lang("invalidAirdropFile")));
					return null;
				}
				String addressStr = parts[0].strip();
				String token = parts[1].strip();
				String amountStr = parts[2].strip();
				Address address;
				try {
					address = Address.create(addressStr);
				} catch (RuntimeException ex) {
					cf.completeExceptionally(new AirdropException(Main.lang("invalidAddress")));
					return null;
				}
				if (address.isMainnet() && networkType != NetworkType.MAINNET) {
					cf.completeExceptionally(new AirdropException(Main.lang("recipientIsAMainnetAddress")));
					return null;
				}
				if (!address.isMainnet() && networkType != NetworkType.TESTNET) {
					cf.completeExceptionally(new AirdropException(Main.lang("recipientIsATestnetAddress")));
					return null;
				}
				try {
					// Only to check validity
					ErgoId.create(token);
				} catch (RuntimeException ex) {
					cf.completeExceptionally(new AirdropException(Main.lang("invalidAirdropFile")));
					return null;
				}
				boolean isErg = token.equals(ErgoInterface.ERG_ID);
				BigDecimal amount;
				try {
					amount = new BigDecimal(amountStr);
				} catch (NumberFormatException ex) {
					cf.completeExceptionally(new AirdropException(Main.lang("amountInvalid")));
					return null;
				}
				if (amount.compareTo(BigDecimal.ZERO) <= 0) {
					cf.completeExceptionally(new AirdropException(Main.lang("amountInvalid")));
					return null;
				}
				Output output = outputMap.computeIfAbsent(address, key -> new Output());
				if (isErg) {
					if (!ErgoInterface.hasValidNumberOfDecimals(amount)) {
						cf.completeExceptionally(new AirdropException(Main.lang("amountHasTooManyDecimals")));
						return null;
					}
					try {
						long nanoErg = ErgoInterface.toNanoErg(amount);
						output.value = output.value == null ? nanoErg : Math.addExact(output.value, nanoErg);
					} catch (ArithmeticException ex) {
						cf.completeExceptionally(new AirdropException(Main.lang("amountInvalid")));
						return null;
					}
				} else {
					if (lastBalance == null) {
						cf.completeExceptionally(new AirdropException(Main.lang("youDoNotHaveEnoughOf_s").formatted(token)));
						return null;
					}
					TokenBalance tokenBalance = lastBalance.confirmedTokens().stream().filter(tb -> tb.id().equals(token)).findAny().orElse(null);
					if (tokenBalance == null) {
						cf.completeExceptionally(new AirdropException(Main.lang("youDoNotHaveEnoughOf_s").formatted(token)));
						return null;
					}
					String displayName = tokenBalance.name() == null ? tokenBalance.id() : tokenBalance.name();
					int tokenDecimals = tokenBalance.decimals();
					if (Utils.getNumberOfDecimalPlaces(amount) > tokenDecimals) {
						cf.completeExceptionally(new AirdropException(Main.lang("token_s_hasInvalidAmount").formatted(displayName)));
						return null;
					}
					try {
						long longAmount = ErgoInterface.longTokenAmount(amount, tokenDecimals);
						tokensSpent.put(token, Math.addExact(tokensSpent.getOrDefault(token, 0L), longAmount));
						output.tokens.put(token, Math.addExact(output.tokens.getOrDefault(token, 0L), longAmount));
					} catch (ArithmeticException ex) {
						cf.completeExceptionally(new AirdropException(Main.lang("token_s_hasInvalidAmount").formatted(displayName)));
						return null;
					}
					tokenInfo.put(token, tokenBalance);
				}
			}
			if (outputMap.isEmpty()) {
				cf.completeExceptionally(new AirdropException(Main.lang("invalidAirdropFile")));
				return null;
			}
			int index = 0;
			for (Map.Entry<Address, Output> entry : outputMap.entrySet()) {
				Address address = entry.getKey();
				Output output = entry.getValue();
				if (output.value == null && output.tokens.isEmpty()) {
					cf.completeExceptionally(new IllegalStateException());
					return null;
				}
				ErgoToken[] recipientTokens = output.tokens.isEmpty()
						? new ErgoToken[0]
						: Utils.foldErgoTokens(output.tokens.entrySet().stream().map(e -> new ErgoToken(e.getKey(), e.getValue()))).toArray(new ErgoToken[0]);
				if (recipientTokens.length <= ErgoInterface.MAX_TOKENS_PER_BOX) {
					OutBoxBuilder builder = txBuilder.outBoxBuilder().contract(address.toErgoContract());
					if (recipientTokens.length > 0)
						builder.tokens(recipientTokens);
					if (output.value == null)
						outBoxes.add(ErgoInterface.buildWithMinimumBoxValue(builder, index));
					else outBoxes.add(builder.value(output.value).build());
					index++;
				} else if (output.value == null) {
					for (int i = 0; i < recipientTokens.length; i += ErgoInterface.MAX_TOKENS_PER_BOX) {
						ErgoToken[] chunk = Arrays.copyOfRange(recipientTokens, i, Math.min(i + ErgoInterface.MAX_TOKENS_PER_BOX, recipientTokens.length));
						OutBoxBuilder builder = txBuilder.outBoxBuilder().contract(address.toErgoContract()).tokens(chunk);
						outBoxes.add(ErgoInterface.buildWithMinimumBoxValue(builder, index++));
					}
				} else {
					List<OutBox> splitBoxes = ErgoInterface.buildBoxesWithTokens(txBuilder, address, output.value, recipientTokens);
					outBoxes.addAll(splitBoxes);
					index += splitBoxes.size();
				}
			}
			long ergSpent = 0;
			for (OutBox outBox : outBoxes) {
				try {
					ergSpent = Math.addExact(ergSpent, outBox.getValue());
				} catch (ArithmeticException ex) {
					cf.completeExceptionally(new AirdropException(Main.lang("amountInvalid")));
					return null;
				}
			}
			long fee = Parameters.MinFee;
			long totalErgNeeded;
			try {
				totalErgNeeded = Math.addExact(ergSpent, fee);
			} catch (ArithmeticException ex) {
				cf.completeExceptionally(new AirdropException(Main.lang("amountInvalid")));
				return null;
			}
			long ergSpentFinal = ergSpent;
			List<ErgoToken> tokenList = tokensSpent.entrySet().stream().map(e -> new ErgoToken(e.getKey(), e.getValue())).toList();
			new SimpleTask<>(() -> {
				List<InputBox> inputBoxes = ErgoInterface.boxSelector(ctx, wallet.addressStream().toList(), ergSpentFinal, tokenList, fee).loadTop();
				return txBuilder
						.addInputs(inputBoxes.toArray(new InputBox[0]))
						.addOutputs(outBoxes.toArray(new OutBox[0]))
						.fee(fee)
						.sendChangeTo(wallet.publicAddress(0))
						.build();
			}).onSuccess(unsignedTx -> {
				cf.complete(new Airdrop(
						unsignedTx,
						totalErgNeeded,
						tokensSpent.entrySet().stream().map(e -> new TokenBalance(e.getKey(), e.getValue(), tokenInfo.get(e.getKey()).decimals(), tokenInfo.get(e.getKey()).name())).toList()));
			}).onFail(t -> {
				Utils.alertTxBuildException(t, totalErgNeeded, tokenList, id -> {
					TokenSummary info = tokenInfo.get(id.toString());
					return info == null ? id.toString() : info.name();
				});
				cf.complete(null);
			}).newThread();
			return null;
		});
		return cf;
	}

	@Override
	public String name() {
		return Main.lang("tool.airdrop");
	}

	@Override
	public Tile tile() {
		return tile;
	}
}
