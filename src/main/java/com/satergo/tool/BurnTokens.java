package com.satergo.tool;

import com.satergo.Main;
import com.satergo.Utils;
import com.satergo.Wallet;
import com.satergo.keystore.WalletKey;
import com.satergo.ergo.ErgoInterface;
import com.satergo.ergo.TokenBalance;
import com.satergo.extra.SimpleTask;
import com.satergo.extra.dialog.SatPromptDialog;
import javafx.geometry.HPos;
import javafx.scene.control.*;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import org.ergoplatform.appkit.*;
import org.ergoplatform.sdk.ErgoId;
import org.ergoplatform.sdk.ErgoToken;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class BurnTokens implements Tool {
	private final Tile tile;

	public BurnTokens() {
		tile = new Tile(1, 1, name());
		tile.setOnAction(event -> {
			SatPromptDialog<List<TokenBalance>> dialog = new SatPromptDialog<>();
			dialog.initOwner(Main.get().stage());
			Main.get().applySameTheme(dialog.getDialogPane().getScene());
			dialog.setMaxHeight(tile.getScene().getWindow().getHeight());
			dialog.setTitle(Main.lang("selectTokensToBurn"));
			GridPane grid = new GridPane();
			grid.setHgap(4);
			ColumnConstraints col0 = new ColumnConstraints();
			col0.setHalignment(HPos.CENTER);
			grid.getColumnConstraints().addAll(col0);
			grid.add(new Label(Main.lang("burn")), 0, 0);
			grid.add(new Label(Main.lang("tokenName")), 1, 0);
			grid.add(new Label(Main.lang("tokenId")), 2, 0);
			grid.add(new Label(Main.lang("amount")), 3, 0);
			if (Main.get().getWallet().lastKnownBalance.get() == null) {
				Utils.alert(Alert.AlertType.INFORMATION, Main.lang("yourWalletHasNoTokens"));
				return;
			}
			List<TokenBalance> tokenBalances = Main.get().getWallet().lastKnownBalance.get().confirmedTokens();
			if (tokenBalances.isEmpty()) {
				Utils.alert(Alert.AlertType.INFORMATION, Main.lang("yourWalletHasNoTokens"));
				return;
			}
			for (int i = 0; i < tokenBalances.size(); i++) {
				TokenBalance tb = tokenBalances.get(i);
				CheckBox checkBox = new CheckBox();
				checkBox.setUserData(tb);
				grid.add(checkBox, 0, i + 1);
				Label name = new Label(tb.name() == null ? Main.lang("unnamed_parentheses") : tb.name());
				name.setLabelFor(checkBox);
				grid.add(name, 1, i + 1);
				grid.add(new Label(tb.id()), 2, i + 1);
				grid.add(new Label(tb.fullAmount().toPlainString()), 3, i + 1);
			}
			dialog.getDialogPane().setContent(new ScrollPane(grid));
			ButtonType burn = new ButtonType(Main.lang("burn"), ButtonBar.ButtonData.OK_DONE);
			dialog.getDialogPane().getButtonTypes().addAll(burn, ButtonType.CANCEL);
			dialog.setResultConverter(param -> {
				if (param == burn) return grid.getChildren().stream()
						.filter(c -> c instanceof CheckBox)
						.filter(c -> ((CheckBox) c).isSelected())
						.map(c -> ((TokenBalance) c.getUserData()))
						.toList();
				return null;
			});
			dialog.showForResult().ifPresent(tokensToBurn -> {
				if (tokensToBurn.isEmpty()) {
					Utils.alert(Alert.AlertType.ERROR, Main.lang("noTokensSelectedBurn"));
					return;
				}
				SatPromptDialog<Boolean> confirmation = new SatPromptDialog<>();
				confirmation.initOwner(Main.get().stage());
				Main.get().applySameTheme(confirmation.getDialogPane().getScene());
				confirmation.setHeaderText(Main.lang("tokenBurnConfirmation"));
				confirmation.getDialogPane().setContent(new Label(tokensToBurn.stream().map(t -> (t.name() == null ? Main.lang("unnamed_parentheses") : t.name()) + " (" + t.id() + "): " + t.fullAmount().toPlainString()).collect(Collectors.joining("\n"))));
				confirmation.getDialogPane().getButtonTypes().addAll(ButtonType.YES, ButtonType.CANCEL);
				confirmation.setResultConverter(t -> t == ButtonType.YES);
				confirmation.showForResult().ifPresent(confirm -> {
					if (!confirm) return;
					Wallet wallet = Main.get().getWallet();
					new SimpleTask<>(() -> Utils.createErgoClient().execute(ctx -> {
						long fee = Parameters.MinFee;
						List<ErgoToken> ergoTokensToBurn = tokensToBurn.stream().map(t -> new ErgoToken(t.id(), t.amount())).toList();
						Map<ErgoId, Long> burnAmounts = new HashMap<>();
						for (ErgoToken token : ergoTokensToBurn) {
							burnAmounts.merge(token.getId(), token.getValue(), Math::addExact);
						}
						Address master = wallet.publicAddress(0);
						List<Address> inputAddresses = wallet.addressStream().toList();
						UnsignedTransactionBuilder txBuilder = ctx.newTxBuilder();
						long requestedOutputErg = Parameters.MinFee;
						List<InputBox> boxesToSpend = List.of();
						long totalErg = 0;
						ErgoToken[] remainingTokens = new ErgoToken[0];
						for (int attempt = 0; attempt < 5; attempt++) {
							boxesToSpend = ErgoInterface.boxSelector(ctx, inputAddresses, requestedOutputErg, ergoTokensToBurn, fee).loadTop();
							totalErg = 0;
							for (InputBox box : boxesToSpend) {
								totalErg = Math.addExact(totalErg, box.getValue());
							}
							ArrayList<ErgoToken> kept = new ArrayList<>();
							for (ErgoToken boxToken : Utils.foldErgoTokens(boxesToSpend.stream().flatMap(box -> box.getTokens().stream()))) {
								long toBurn = burnAmounts.getOrDefault(boxToken.getId(), 0L);
								long remaining = boxToken.getValue() - toBurn;
								if (remaining > 0) {
									kept.add(new ErgoToken(boxToken.getId(), remaining));
								}
							}
							remainingTokens = kept.toArray(new ErgoToken[0]);
							long requiredOutputErg = ErgoInterface.minimumErgForTokens(txBuilder, master, remainingTokens);
							if (totalErg - fee >= requiredOutputErg) {
								break;
							}
							requestedOutputErg = requiredOutputErg;
						}
						List<OutBox> outBoxes = ErgoInterface.buildBoxesWithTokens(txBuilder, master, totalErg - fee, remainingTokens);
						return txBuilder
								.addInputs(boxesToSpend.toArray(new InputBox[0]))
								.addOutputs(outBoxes.toArray(new OutBox[0]))
								.fee(fee)
								// This will not be used, but it is required to call it
								// It would be nice to add no boxes and only have the change but Appkit does not allow that
								// so we build the change box manually and call this just to fulfill the requirement
								.sendChangeTo(master)
								.tokensToBurn(ergoTokensToBurn.toArray(new ErgoToken[0]))
								.build();
					})).onSuccess(unsignedTx -> {
						SignedTransaction signedTx = Utils.createErgoClient().execute(ctx -> {
							try {
								return wallet.key().sign(ctx, unsignedTx, wallet.myAddresses.keySet(), 0);
							} catch (WalletKey.Failure e) {
								// user already informed
								return null;
							}
						});
						if (signedTx == null) return;
						new SimpleTask<>(() -> wallet.transact(signedTx))
								.onSuccess(txId -> {
									if (txId != null) Utils.textDialogWithCopy(Main.lang("transactionId"), txId);
								})
								.onFail(Utils::alertUnexpectedException)
								.newThread();
					}).onFail(Utils::alertUnexpectedException).newThread();
				});
			});
		});
	}

	@Override
	public String name() {
		return Main.lang("tool.burnTokens");
	}

	@Override
	public Tile tile() {
		return tile;
	}
}
